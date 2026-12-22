"""Deterministic validation on a broker-owned snapshot, transported over stdin."""
import base64
import json
import posixpath
import re
import sys
from html.parser import HTMLParser
from urllib.parse import unquote, urlsplit


def unique(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("Duplicate JSON property")
        result[key] = value
    return result


def reject_constant(value):
    raise ValueError("Non-JSON number")


def decode(value):
    content = base64.b64decode(value, validate=True).decode("utf-8")
    return json.loads(content, object_pairs_hook=unique, parse_constant=reject_constant)



def interpretation_json(payload):
    text = base64.b64decode(payload, validate=True).decode("utf-8-sig").strip()
    fenced = re.fullmatch(r"```(?:json)?[ \t]*\r?\n([\s\S]*?)\r?\n```", text, re.IGNORECASE)
    return json.loads(fenced[1] if fenced else text, object_pairs_hook=unique, parse_constant=reject_constant)


def scoped_interpretation(payload):
    value = interpretation_json(payload)
    scope = value.get("data_scope") if isinstance(value, dict) else None
    # Only project an explicit category. Source is descriptive, never an asset
    # selection or an authorization input. Keep the original snapshot untouched.
    if (isinstance(scope, dict) and "category" in scope
            and scope.keys() <= {"category", "source"}
            and isinstance(scope.get("source", ""), str)):
        value["data_scope"] = scope["category"]
    elif isinstance(scope, str):
        # A single source tag is metadata, just like the object form's source.
        # Do not infer a scope from free text or accept a second decision.
        tag = re.fullmatch(r"(INPUT_ONLY|EXTERNAL):([A-Za-z][A-Za-z0-9_.-]{0,63})", scope)
        if tag and tag[2].upper() not in ("INPUT_ONLY", "EXTERNAL"):
            value["data_scope"] = tag[1]
    return value


def interpretation_projection(payload, legacy):
    value = interpretation_json(payload)
    if isinstance(value, list) and len(value) == 1:
        value = value[0]
    if not isinstance(value, dict):
        raise ValueError("Expected one interpretation object")
    wrappers = [value[k] for k in ("plan", "interpretation_plan", "interpretationPlan", "result") if k in value]
    if wrappers:
        if len(wrappers) != 1 or not isinstance(wrappers[0], dict) or any(
            k in value for k in ("user_intent", "userIntent", "businessObjective",
                                 "business_objective", "required_data", "requiredData")
        ):
            raise ValueError("Ambiguous interpretation wrapper")
        value = wrappers[0]

    result = {}
    def read(*names):
        fields = [value[key] for key in names if key in value]
        if len(fields) > 1 and any(field != fields[0] for field in fields[1:]):
            raise ValueError("Conflicting interpretation fields")
        return fields[0] if fields else None

    intent = read("user_intent", "userIntent", "businessObjective", "business_objective")
    if intent is not None:
        result["user_intent"] = intent
    needed = read("required_data", "requiredData")
    if needed is not None:
        result["required_data"] = [needed] if isinstance(needed, str) else needed
    if legacy:
        keywords = read("asset_keywords", "assetKeywords")
        if keywords is not None:
            result["asset_keywords"] = [keywords] if isinstance(keywords, str) else keywords
    requirement = read("analysis_requirement", "analysisRequirement")
    if isinstance(requirement, dict):
        # Only carry descriptive text. Instructions, tool inputs and other objects
        # never become part of the explanation consumed by the Java planner.
        fragments = []
        for key in ("objective", "scope", "deliverables"):
            item = requirement.get(key)
            if isinstance(item, list):
                fragments.extend(text for text in item if isinstance(text, str) and text.strip())
            elif isinstance(item, str) and item.strip():
                fragments.append(item)
        requirement = fragments
    if isinstance(requirement, (str, list)) and requirement:
        result["analysis_requirement"] = requirement
    if not legacy and "interaction" in value:
        result["interaction"] = value["interaction"]
    if len(json.dumps(result, ensure_ascii=True)) > 16000:
        raise ValueError("Interpretation projection too large")
    return result


def catalog(request, manifest_name):
    files = request["inputs"]
    manifest = decode(next(raw for path, raw in files.items() if path.endswith("/" + manifest_name)))
    cards = list(manifest.get("candidates", []))
    for page in manifest.get("catalogFiles", []):
        if page.get("catalogType") == "workflow":
            continue
        cards.extend(decode(files[page["path"]]))
    return manifest, cards


def parameter_matches(value, schema, depth=0):
    if depth > 24:
        return False
    checks = {"boolean": lambda v: type(v) is bool, "number": lambda v: type(v) in (int, float),
              "integer": lambda v: type(v) is int, "array": lambda v: isinstance(v, list),
              "object": lambda v: isinstance(v, dict), "string": lambda v: isinstance(v, str),
              "null": lambda v: v is None}
    types = schema.get("type", [])
    types = [types] if isinstance(types, str) else types
    if types and not any(checks.get(kind, lambda _: True)(value) for kind in types):
        return False
    if isinstance(value, list) and isinstance(schema.get("items"), dict):
        return all(parameter_matches(item, schema["items"], depth + 1) for item in value)
    if isinstance(value, dict):
        properties = schema.get("properties", {})
        return all(parameter_matches(item, properties[key], depth + 1) if key in properties
                   else schema.get("additionalProperties") is not False for key, item in value.items())
    return True


class ReportReferences(HTMLParser):
    def __init__(self):
        super().__init__()
        self.paths = []

    def handle_starttag(self, tag, attrs):
        key = {"img": "src", "script": "src", "link": "href", "source": "src"}.get(tag)
        if key:
            self.paths.extend(value for name, value in attrs if name == key and value)


def validate_analysis(request):
    errors = []
    warnings = request.setdefault("_warnings", [])
    paths = {row["path"] for row in request["artifacts"]}
    documents = request["documents"]

    def issue(code, path, message, hint):
        findings = warnings if code.startswith("REPORT_") else errors
        findings.append(dict(code=code, path=path, message=message, repairHint=hint))

    schema = {}
    for path, raw in request.get("inputs", {}).items():
        if path.endswith("/result-schema.json"):
            schema = decode(raw)
        elif path.endswith("/data-supply-manifest.json") and not schema:
            schema = decode(raw).get("resultSchema", {})
    for row in request["artifacts"]:
        path = row["path"]
        if row["type"] == "RESULT":
            try:
                value = decode(documents[path])
            except (ValueError, RecursionError):
                issue("INVALID_JSON", path, "Result is not strict JSON", "Repair the existing result file")
                continue
            if isinstance(value, dict) and ("evidenceBoundResults" in value or
                    str(value.get("schemaVersion", "")).startswith("analysis.evidence-bound-results.")):
                from analysis_sdk.bound_results import preflight
                for finding in preflight(value)["findings"]:
                    index, field = finding.get("metricIndex"), finding.get("field")
                    location = f"metrics[{index}]" if index is not None else "document"
                    if field:
                        location += "." + field
                    issue("RESULT_SCHEMA_INVALID", path, f"Invalid evidence-bound result at {location}",
                          "Use the SDK result schema and check the edited file before selecting it again")
            if isinstance(schema, dict) and (not parameter_matches(value, schema) or
               isinstance(value, dict) and not set(schema.get("required", [])).issubset(value)):
                issue("RESULT_SCHEMA_INVALID", path, "Result differs from the declared structure", "Correct the reported result without recollecting data")
        if row["type"] != "REPORT":
            continue
        try:
            report = base64.b64decode(documents[path], validate=True).decode("utf-8")
        except ValueError:
            report = ""
        if not report.strip():
            issue("REPORT_CONTENT_INVALID", path, "Expected a nonempty UTF-8 report", "Correct the report encoding or contents")
        elif path.lower().endswith(".html"):
            parser = ReportReferences()
            try:
                parser.feed(report)
                parser.close()
            except (AssertionError, ValueError):
                issue("REPORT_CONTENT_INVALID", path, "Malformed HTML report", "Repair the HTML structure")
                continue
            for ref in parser.paths:
                try:
                    url = urlsplit(ref)
                except ValueError:
                    issue("REPORT_REFERENCE_INVALID", path, "Malformed report attachment URL", "Correct the attachment reference")
                    continue
                if not url.scheme and not url.netloc and url.path and not url.path.startswith("/"):
                    target = posixpath.normpath(posixpath.join(posixpath.dirname(path), unquote(url.path)))
                    if target not in paths:
                        issue("REPORT_ATTACHMENT_MISSING", path, "Local report attachment is absent from delivery", "Include the referenced file or correct its relative path")
    return errors[:32]


def validate(request):
    if request["contractVersion"] == "data-analysis.v1":
        return validate_analysis(request)
    errors = []

    def issue(code, path, message, hint):
        errors.append(dict(code=code, path=path, message=message, repairHint=hint))

    def text(value):
        return isinstance(value, str) and bool(value.strip())

    def text_list(value):
        return isinstance(value, list) and len(value) <= 64 and all(map(text, value))

    try:
        if request.get("normalizeInterpretation") and request["contractVersion"] in ("interpretation.v1", "interpretation.v2"):
            value = interpretation_projection(request["artifactBase64"], request["contractVersion"] == "interpretation.v1")
            request["_normalizedInterpretation"] = value
        elif request.get("normalizeInterpretation") and request["contractVersion"] == "interpretation.v3":
            value = scoped_interpretation(request["artifactBase64"])
            request["_normalizedInterpretation"] = value
        else:
            value = decode(request["artifactBase64"])
    except (ValueError, RecursionError):
        issue("INVALID_JSON", "$", "Expected one JSON object with unique, unambiguous fields", "Repair JSON syntax in the current artifact")
        return errors
    if not isinstance(value, dict):
        issue("INVALID_TYPE", "$", "Expected an object", "Use the node contract's object structure")
        return errors
    contract = request["contractVersion"]
    if contract == "interpretation.v3":
        if set(value) != {"data_scope", "user_intent", "asset_keywords"}:
            issue("INVALID_FIELDS", "$", "Expected user_intent, asset_keywords and data_scope", "Use declared fields only")
        if "data_scope" in value and value["data_scope"] not in ("INPUT_ONLY", "EXTERNAL"):
            issue("INVALID_SCOPE", "$.data_scope", "Invalid data scope", "Use INPUT_ONLY or EXTERNAL")
        if not text(value.get("user_intent")):
            issue("INVALID_TYPE", "$.user_intent", "Expected a concise business objective", "Describe the user's objective")
        terms = value.get("asset_keywords")
        if not text_list(terms) or len(terms) > 4 or any(len(term) > 128 for term in terms):
            issue("INVALID_TYPE", "$.asset_keywords", "Expected up to four short asset names or identifiers",
                  "Copy asset names from the question, or use an empty array")
        return errors
    if contract in ("catalog-selection.v1", "asset-selection.v1", "asset-search.v1"):
        key, fields, ids = "queryTerms", {"queryTerms"}, None
        if contract == "catalog-selection.v1":
            _, cards = catalog(request, "catalog-manifest.json")
            key, fields, ids = "selectedTemplateIds", {"selectedTemplateIds"}, {card["templateId"] for card in cards}
        elif contract == "asset-selection.v1":
            _, cards = catalog(request, "discovery-input.json")
            key, fields, ids = "selectedAssetIds", {"selectedAssetIds", "selectionStatus"}, {card["assetId"] for card in cards}
            if "selectionStatus" in value and value["selectionStatus"] not in ("MATCHED", "TARGET_NOT_FOUND", "AMBIGUOUS_TARGET"):
                issue("INVALID_SELECTION_STATUS", "$.selectionStatus", "Unknown selection status", "Use a status declared in the Skill")
            if "selectionStatus" in value and (value["selectionStatus"] == "MATCHED") != bool(value.get(key)):
                issue("INVALID_SELECTION_STATUS", "$.selectionStatus", "Status differs from the selection", "Align the status with the selected IDs")
        if contract == "asset-search.v1":
            frozen = next((raw for path, raw in request.get("inputs", {}).items()
                           if path.endswith("/discovery-input.json")), None)
            if frozen and decode(frozen).get("includeFinancialDataDecision") is True:
                fields.add("financial_data_required")
                if type(value.get("financial_data_required")) is not bool:
                    issue("FINANCIAL_DATA_DECISION_REQUIRED", "$.financial_data_required",
                          "Expected a boolean evidence decision", "Use true or false according to the retrieval Skill")
        if contract == "asset-selection.v1" and value.keys() - fields:
            issue("UNEXPECTED_SELECTION_FIELDS", "$", "Unexpected proposal fields",
                  "Use selectedAssetIds and optional selectionStatus only")
        if contract == "asset-selection.v1" and key not in value:
            issue("SELECTION_IDS_REQUIRED", "$." + key, "Selection IDs field is missing",
                  "Supply an array of catalog IDs, or an empty array for an unmatched target")
        elif contract == "asset-selection.v1" and not text_list(value.get(key)):
            proposed_ids = value[key]
            received = type(proposed_ids).__name__ if not isinstance(proposed_ids, list) else "invalid list items or size"
            issue("INVALID_SELECTION_IDS", "$." + key, "Expected a bounded list of nonempty strings; received " + received,
                  "Use up to 64 strings copied from the catalog")
        elif contract != "asset-selection.v1" and (value.keys() - fields or not text_list(value.get(key))):
            issue("INVALID_SELECTION", "$." + key, "Expected a list of bounded nonempty strings", "Use only the selection fields declared in the Skill")
        else:
            seen = set()
            for i, entry in enumerate(value[key]):
                if entry in seen or ids is not None and entry not in ids:
                    issue("CATALOG_REFERENCE_INVALID", f"$.{key}[{i}]", "Duplicate or unknown Catalog ID", "Use a unique ID from the frozen Catalog")
                seen.add(entry)
        return errors[:32]
    if contract == "parameter-binding.v1":
        files = request["inputs"]
        descriptor = decode(next(raw for path, raw in files.items() if path.endswith("/template-input.json")))
        if "catalog" in descriptor:
            descriptor = decode(files[descriptor["catalog"]["path"]])
        templates = {row["templateId"]: row.get("parameterSchema", {}) for row in descriptor["templates"]}
        if set(value) != {"parameterProtocols"} or not isinstance(value["parameterProtocols"], list) or len(value["parameterProtocols"]) > 64:
            issue("INVALID_PARAMETER_ENVELOPE", "$.parameterProtocols", "Expected a bounded list of proposals", "Follow the parameter Skill example")
            return errors
        seen = set()
        for i, row in enumerate(value["parameterProtocols"]):
            path = f"$.parameterProtocols[{i}]"
            if not isinstance(row, dict) or set(row) != {"protocol_version", "template_id", "arguments", "unresolved_parameters"} or row["protocol_version"] != "template_parameter_protocol_v2" or not isinstance(row["arguments"], dict) or not text_list(row["unresolved_parameters"]):
                issue("INVALID_PARAMETER_PROPOSAL", path, "Malformed parameter proposal", "Correct the proposal fields, leaving unknown arguments unresolved")
                continue
            name = row["template_id"]
            if not isinstance(name, str) or name not in templates or name in seen:
                issue("CATALOG_REFERENCE_INVALID", path + ".template_id", "Unknown or repeated template", "Use the previously selected template ID")
                continue
            seen.add(name)
            properties = templates[name].get("properties", {})
            for field, arg in row["arguments"].items():
                evidence = arg.get("evidence") if isinstance(arg, dict) else None
                if (field not in properties or not isinstance(evidence, dict)
                    or set(arg) != {"value", "source", "evidence"} or not text(evidence.get("quote"))
                    or evidence.keys() - {"quote", "interpretation"}
                    or ("interpretation" in evidence and evidence["interpretation"] != "model")
                    or arg.get("source") != "user_query" or arg["value"] is None
                    or not parameter_matches(arg["value"], properties[field])):
                    issue("INVALID_PARAMETER", path + ".arguments[" + json.dumps(field[:96]) + "]", "Undeclared parameter, incompatible value or missing provenance", "Follow the template definition or record the field as unresolved")
            if any(field not in properties for field in row["unresolved_parameters"]):
                issue("INVALID_PARAMETER", path + ".unresolved_parameters", "Undeclared parameter", "Keep only declared parameter names")
        if seen != templates.keys():
            issue("REQUIRED_PROPOSAL", "$.parameterProtocols", "Every selected template requires a proposal", "Add missing template proposals, keeping unknown parameters unresolved")
        return errors[:32]
    checks = {"user_intent": text, "required_data": text_list}
    if request["contractVersion"] == "interpretation.v1":
        checks["asset_keywords"] = text_list
    for name, check in checks.items():
        if name not in value:
            issue("REQUIRED_FIELD", "$." + name, "Required field is absent", "Add this field from the current task inputs")
        elif not check(value[name]):
            issue("INVALID_TYPE", "$." + name, "Field does not match the contract", "Correct this field using the Skill example")
    optional = "analysis_requirement"
    if optional in value and not (text(value[optional]) or value[optional] and text_list(value[optional])):
        issue("INVALID_TYPE", "$." + optional, "Expected text or a nonempty text list", "Correct or remove this optional field")
    optional_fields = {optional}
    if contract == "interpretation.v2":
        optional_fields.add("interaction")
        if "interaction" in value:
            card = value["interaction"]
            allowed = {"schemaVersion", "type", "title", "description", "items", "expectedDeliverables"}
            if isinstance(card, dict) and card.get("type") == "TEXT_INPUT":
                allowed -= {"items", "expectedDeliverables"}
            if not isinstance(card, dict) or card.keys() - allowed:
                issue("INVALID_INTERACTION", "$.interaction", "Expected a card with supported fields",
                      "Use the declared fields for this interaction type")
            else:
                def bounded(item, size):
                    return text(item) and len(item) <= size

                for key, valid in (
                    ("schemaVersion", card.get("schemaVersion") == "1.0"),
                    ("type", card.get("type") in ("INFORMATION", "TEXT_INPUT")),
                    ("title", bounded(card.get("title"), 160)),
                    ("description", "description" not in card or bounded(card["description"], 1000)),
                ):
                    if not valid:
                        issue("INVALID_INTERACTION", f"$.interaction.{key}", "Invalid interaction field",
                              "Use the informational interaction contract")
                for key in ("items", "expectedDeliverables"):
                    if key not in card:
                        continue
                    rows = card[key]
                    if not isinstance(rows, list) or not 1 <= len(rows) <= 12:
                        issue("INVALID_INTERACTION", f"$.interaction.{key}", "Expected 1 to 12 entries", "Supply a bounded list or omit it")
                        continue
                    for index, row in enumerate(rows):
                        valid = bounded(row, 240) if key == "expectedDeliverables" else (
                            isinstance(row, dict) and not row.keys() - {"label", "description"}
                            and bounded(row.get("label"), 160)
                            and ("description" not in row or bounded(row["description"], 400)))
                        if not valid:
                            issue("INVALID_INTERACTION", f"$.interaction.{key}[{index}]", "Invalid display entry",
                                  "Use plain text and the allowed display fields")
    for name in sorted(value.keys() - checks.keys() - optional_fields):
        issue("UNEXPECTED_FIELD", "$[" + json.dumps(name[:96]) + "]", "Unsupported field", "Remove this field and preserve valid fields")
        if len(errors) >= 32:
            break
    return errors[:32]


def main():
    request = json.load(sys.stdin)
    nodes = {"interpretation.v1": "INTERPRETATION", "interpretation.v2": "INTERPRETATION",
             "interpretation.v3": "INTERPRETATION", "catalog-selection.v1": "CATALOG_SELECTION",
             "asset-selection.v1": "CATALOG_SELECTION", "asset-search.v1": "CATALOG_SELECTION",
             "parameter-binding.v1": "PARAMETER_BINDING", "data-analysis.v1": "DATA_ANALYSIS"}
    if request["contractVersion"] not in nodes:
        raise ValueError("Unknown contract")
    errors = validate(request)
    receipt = {"valid": not errors, "nodeType": nodes[request["contractVersion"]],
               "contractVersion": request["contractVersion"], "validatorVersion": "1.0.0",
               "errors": errors, "warnings": request.get("_warnings", [])[:32]}
    if not errors and "_normalizedInterpretation" in request:
        receipt["normalizedInterpretation"] = request["_normalizedInterpretation"]
    if not errors and request["contractVersion"] == "parameter-binding.v1":
        for index, row in enumerate(decode(request["artifactBase64"])["parameterProtocols"]):
            if row["unresolved_parameters"]:
                receipt["warnings"].append({"code": "BUSINESS_INPUT_UNRESOLVED",
                    "path": f"$.parameterProtocols[{index}].unresolved_parameters",
                    "message": "Business inputs remain unresolved"})
    for path, payload in request.get("inputs", {}).items():
        if path.endswith(("/catalog-manifest.json", "/discovery-input.json", "/template-input.json")):
            descriptor = decode(payload)
            version = descriptor.get("catalogVersion") or descriptor.get("catalog", {}).get("sha256")
            if isinstance(version, str):
                receipt["catalogVersion"] = version
    print(json.dumps(receipt, ensure_ascii=True, separators=(",", ":")))


if __name__ == "__main__":
    main()
