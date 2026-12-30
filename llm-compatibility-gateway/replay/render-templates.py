"""Rebuild the pinned Chat Template fixtures without downloading or executing repository code.

Usage: python replay/render-templates.py PATH_WITH_tpl0_through_tpl11
The files must be saved with their manifest keys as filenames. Requires Jinja2 3.1.6.
"""
import hashlib
import json
from pathlib import Path
import re
import sys

from jinja2.sandbox import ImmutableSandboxedEnvironment

corpus = Path(__file__).with_name("corpus")
manifest = json.loads((corpus / "sources.json").read_text("utf-8"))
env = ImmutableSandboxedEnvironment(trim_blocks=True, lstrip_blocks=True,
                                   extensions=["jinja2.ext.loopcontrols"])
env.filters["tojson"] = lambda x, **kw: json.dumps(x, ensure_ascii=False, **kw)


def invalid(message):
    raise ValueError(message)


def render(index):
    key = f"tpl{index}"
    data = (Path(sys.argv[1]) / key).read_bytes()
    if hashlib.sha256(data).hexdigest() != manifest[key]["sha256"]:
        raise ValueError(f"Different source revision for {key}")
    template = data.decode("utf-8")
    if index in (0, 1, 7, 8, 9, 10):
        template = json.loads(template)["chat_template"]
    template = re.sub(r"(\{%-?\s*)(end)?generation(\s*-?%\})",
                      lambda m: m[1] + ("endif" if m[2] else "if true") + m[3], template)
    args = {"filePath": "input/核对.xlsx", "offset": 17, "limit": 90}
    arguments = args if index < 7 else json.dumps(args, ensure_ascii=False)
    calls = [{"id": "history", "type": "function", "function": {"name": "read", "arguments": arguments}}]
    messages = [{"role": "user", "content": "check"},
                {"role": "assistant", "content": "" if index < 7 or index == 10 else None, "tool_calls": calls}]
    properties = {k: {"type": "integer" if isinstance(v, int) else "string"} for k, v in args.items()}
    tools = [{"type": "function", "function": {"name": "read", "description": "read file",
              "parameters": {"type": "object", "properties": properties}}}]
    text = env.from_string(template).render(messages=messages, tools=tools, add_generation_prompt=False,
        enable_thinking=False, raise_exception=invalid, bos_token="<｜begin▁of▁sentence｜>",
        eos_token="<｜end▁of▁sentence｜>")
    start, end = ("<tool_call>", "</tool_call>") if index < 7 else ("<｜tool▁calls▁begin｜>", "<｜tool▁calls▁end｜>")
    raw = text[text.rindex(start):text.rindex(end)+len(end) if end in text else None]
    dialect = (["qwen25", "qwen-json"] + ["qwen"]*5 + ["deepseek-v3"]*4 + ["deepseek-v31"])[index]
    return dict(source=key, format=dialect, raw=raw, expected=[["read", args]])


fixtures = [render(i) for i in range(12)]
if fixtures != json.loads((corpus / "templates.json").read_text("utf-8")):
    raise ValueError("Rendered fixtures differ from the committed corpus")
print("12 pinned template fixtures reproduced")
