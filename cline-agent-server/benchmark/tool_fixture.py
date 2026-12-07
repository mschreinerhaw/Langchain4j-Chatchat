"""Deterministic OpenAI stream for exercising the real Native Coding tools."""

import json


FIXTURE_NAME = "sample.py"
FIXTURE_BYTES = b'print("line-one")\nprint("parity-marker")\nprint("line-three")\n'
FIXTURE_PATH = "/workspace/" + FIXTURE_NAME
STEPS = [
    ("read_files", {"files": [{"path": FIXTURE_PATH, "start_line": 2, "end_line": 2}]}),
    ("search_codebase", {"queries": ["parity-marker"]}),
    ("editor", {"path": FIXTURE_PATH, "old_text": "parity-marker", "new_text": "edited-marker"}),
    ("run_commands", {"commands": ["pwd", "python sample.py"]}),
    ("run_commands", {"commands": [
        "python -c \"import sys; print('stdout-marker'); print('stderr-marker', file=sys.stderr); raise RuntimeError('trace-marker')\""
    ]}),
]


def chunks(index, model, has_submit_tool=False):
    if not 1 <= index <= len(STEPS) + 1:
        raise ValueError("Unexpected request beyond the fixed tool fixture")
    stream_id = f"parity-response-{index}"

    def encode(delta, ending=None):
        body = {"id": stream_id, "object": "chat.completion.chunk", "created": 0, "model": model,
                "choices": [{"index": 0, "delta": delta, "finish_reason": ending}]}
        return b"data: " + json.dumps(body).encode() + b"\n\n"

    yield encode({"role": "assistant"})
    if index <= len(STEPS) or has_submit_tool:
        tool, arguments = (STEPS[index - 1] if index <= len(STEPS) else
                           ("submit_and_exit", {"summary": "The fixed tool fixture is complete.",
                                                "verified": True}))
        call = {"id": f"parity-tool-{index}", "index": 0, "type": "function",
                "function": {"name": tool, "arguments": json.dumps(arguments)}}
        yield encode({"tool_calls": [call]})
        yield encode({}, "tool_calls")
    else:
        yield encode({"content": "The fixed tool fixture is complete."})
        yield encode({}, "stop")
    yield b"data: [DONE]\n\n"
