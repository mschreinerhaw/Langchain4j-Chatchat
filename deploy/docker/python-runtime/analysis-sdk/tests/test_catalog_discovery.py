import unittest
from types import SimpleNamespace

from analysis_sdk.catalog_discovery import search_catalog
from analysis_sdk.native_evidence import summarize


def dataset(name, field, declarations=None, *, status="DELIVERED_SNAPSHOT"):
    item = {"semanticStatus": "DECLARED", "declaration": declarations} if declarations else {
        "semanticStatus": "UNKNOWN",
    }
    return SimpleNamespace(id=name, path=f"input/data/{name}.jsonl", fields=(field,), format="JSONL", status=status,
                           semantics={"fields": {field: item}})


class CatalogDiscoveryTest(unittest.TestCase):
    def test_paginates_same_named_fields_without_inferring_their_semantics(self):
        current = dataset("queue-open", "tickets", {"statisticKind": "GAUGE", "timeScope": "CURRENT"})
        cumulative = dataset("queue-count", "tickets", {"statisticKind": "COUNTER", "timeScope": "CUMULATIVE"})
        absent = dataset("queue-old", "tickets", status="MISSING")
        empty = dataset("queue-empty", "tickets", status="VERIFIED_EMPTY_SNAPSHOT")
        context = SimpleNamespace(list_datasets=lambda: [cumulative, absent, empty, current])
        first = search_catalog(context, "tickets")
        last = search_catalog(context, "tickets", first["nextOffset"])
        self.assertEqual([hit["statisticKind"] for hit in first["candidates"]], ["COUNTER", "UNKNOWN", "UNKNOWN"])
        self.assertEqual([hit["inputStatus"] for hit in first["candidates"]],
                         ["DELIVERED_SNAPSHOT", "MISSING", "VERIFIED_EMPTY_SNAPSHOT"])
        self.assertEqual(last["candidates"][0]["datasetReference"], "queue-open")
        self.assertEqual(last["candidates"][0]["statisticKind"], "GAUGE")
        self.assertEqual(last["candidates"][0]["workspacePath"], "input/data/queue-open.jsonl")
        self.assertNotIn("value", last["candidates"][0])
        self.assertIsNone(last["nextOffset"])
        self.assertEqual(search_catalog(context, "tickets current")["candidates"][0]["datasetReference"], "queue-open")
        self.assertEqual(search_catalog(context, "not-present")["status"], "NO_MATCH")
        self.assertEqual(search_catalog(context, "not-present")["browseQuery"], "*")
        inventory = search_catalog(context, "*")
        self.assertTrue(all("fieldName" not in row for row in inventory["candidates"]))
        self.assertEqual(search_catalog(context, "*", inventory["nextOffset"])["candidates"][0]["datasetReference"],
                         "queue-open")

    def test_refuses_unbounded_search_parameters(self):
        context = SimpleNamespace(list_datasets=lambda: [])
        for query, offset in [("", 0), ("***", 0), ("x" * 129, 0), ("x", -1), ("x", True)]:
            with self.assertRaises(ValueError):
                search_catalog(context, query, offset)

    def test_search_hint_uses_the_requested_scope_without_exposing_candidate_data(self):
        question = SimpleNamespace(targetStatisticType="GAUGE", targetVersionKind="INSTANCE_RUNTIME",
                                   targetTimeScope="CURRENT")
        row = {"evidenceStatus": "UNKNOWN", "diagnostics": [], "evidenceReference": None,
               "sourceCompleteness": "UNKNOWN", "nullState": "UNKNOWN", "checks": {}}
        result = summarize({"candidateSources": [row]}, question)
        self.assertEqual(result["alternateSearch"], {"tool": "analysis__search_catalog", "query": "GAUGE CURRENT"})
        self.assertNotIn("alternateSearch", summarize({"candidateSources": [row | {"evidenceStatus": "MATCH"}]}, question))
        bound = row | {"evidenceReference": "dataset://example", "sourceCompleteness": "COMPLETE",
                       "nullState": "FIELD_NOT_IN_CATALOG", "sampleTime": "private-value"}
        receipt = summarize({"candidateSources": [bound]}, question)["candidates"][0]
        self.assertEqual(receipt["reasonCode"], "FIELD_NOT_IN_CATALOG")
        self.assertEqual(receipt["metadataAvailable"], ["sampleTime"])
        self.assertNotIn("private-value", str(receipt))


if __name__ == "__main__":
    unittest.main()
