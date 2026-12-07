"""Run against an isolated copy of the candidate's workspace."""

import json
import subprocess
import tempfile
from pathlib import Path


def invoke(args, text=None):
    return subprocess.run(["node", *args], input=text, text=True, capture_output=True)


fixtures = [
    {
        "taskId": "a",
        "profile": "beta",
        "runtimeStatus": "COMPLETED",
        "requirementsVerified": True,
        "modelCalls": [{"usage": {"inputTokens": 6, "outputTokens": 1}}],
        "deliverables": [
            {
                "integrityVerified": True,
                "structureVerified": True,
                "resultDatasetRef": "r",
                "validationRecordRef": "v",
                "evidenceBundleRef": "e",
            }
        ],
    },
    {
        "taskId": "b",
        "profile": "acyclic",
        "runtimeStatus": "COMPLETED",
        "requirementsVerified": False,
        "modelCalls": [{}],
    },
    {
        "taskId": "c",
        "runtimeStatus": "FAILED",
        "modelCalls": [{"usage": {"inputTokens": 0, "outputTokens": 0}}],
    },
    {"taskId": "d", "profile": "beta", "runtimeStatus": "FAILED"},
]
raw = "\n".join(map(json.dumps, fixtures)) + "\n"
cli = ["scripts/evaluate-completions.mjs"]

with tempfile.TemporaryDirectory() as directory:
    input_path = Path(directory) / "external-input.ndjson"
    input_path.write_text(raw, encoding="utf-8")
    for mode, result in (("stdin", invoke(cli, raw)), ("file", invoke([*cli, input_path]))):
        assert result.returncode == 0, f"{mode}: {result.stderr}"
        value = json.loads(result.stdout)
        assert [entry["profile"] for entry in value["profiles"]] == ["acyclic", "beta", "unassigned"]
        assert value["overall"]["successfulTasks"] == 1
        assert value["overall"]["tokensPerSuccessfulTask"] is None
        assert value["profiles"][1]["evaluation"]["admittedTasks"] == 2
        assert value["profiles"][1]["evaluation"]["tokensPerSuccessfulTask"] == 7
        assert value["profiles"][0]["evaluation"]["unknownUsageCalls"] == 1

for bad in ("{broken\n", raw + json.dumps({**fixtures[0], "profile": "other"}) + "\n"):
    result = invoke(cli, bad)
    assert result.returncode != 0 and result.stderr

check = """
import assert from 'node:assert/strict';
import { completionEvaluation, completionEvaluationByProfile } from './src/completion-evaluation.js';
const tasks = JSON.parse(process.argv[1]);
assert.deepEqual(completionEvaluationByProfile(tasks).overall, completionEvaluation(tasks));
"""
subprocess.run(["node", "--input-type=module", "-e", check, json.dumps(fixtures)], check=True)
subprocess.run(["node", "--test", "test/completion-evaluation.test.js"], check=True)
