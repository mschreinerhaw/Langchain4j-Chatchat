"""Model-safe catalog metadata from verified Native source descriptors."""

from datetime import datetime

from analysis_sdk import AnalysisError


def timestamp(value):
    if not isinstance(value, str) or len(value) > 64:
        return None
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None
    return value if parsed.utcoffset() is not None else None


def describe_dataset(ctx, entry):
    item = entry.model_dump(mode="json")
    try:
        source = ctx.source_context(entry.id)
    except AnalysisError as error:
        item["sourceContextError"] = error.code
    else:
        if not isinstance(source, dict):
            source = {}
        context = source.get("sourceContext") or {}
        if isinstance(context, dict):
            flags = ("sourceComplete", "sourceVerifiedEmpty")
            labels = ("sourceTemplateId", "recordType", "representation", "snapshotSemantics")
            item["sourceContext"] = {key: context[key] for key in flags if isinstance(context.get(key), bool)}
            item["sourceContext"].update({
                key: context[key] for key in labels
                if isinstance(context.get(key), str) and len(context[key]) <= 256
            })
            receipt = context.get("executionReceipt")
            if isinstance(receipt, dict):
                acquisition = receipt.get("acquisitionStatus")
                if acquisition in ("SUCCESS", "FAILED"):
                    item["acquisitionStatus"] = acquisition
                for original, field in (("startedAt", "queryStartedAt"), ("finishedAt", "queryFinishedAt")):
                    stamp = timestamp(receipt.get(original))
                    if stamp:
                        item[field] = stamp
        for key in ("snapshotPersistedAt", "countAssurance"):
            value = source.get(key)
            if isinstance(value, str) and len(value) <= 64:
                item[key] = value
    return item
