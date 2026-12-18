"""Task-local MCP writer for a single Markdown report in a JSON result row."""
import json
import os
import secrets
import sys

TOOL = {
    "name": "section",
    "description": (
        "Write output/result/result.json one Markdown section at a time. Use for reportMarkdown "
        "reports instead of sending the entire report in one write. Call sequentially, starting "
        "at 1. Each call contains one section only, up to 1600 characters. Set final=true only "
        "on the last section to publish all sections as a single JSON object. No other file is needed."
    ),
    "inputSchema": {"type": "object", "additionalProperties": False,
                    "required": ["index", "markdown", "final"], "properties": {
                        "index": {"type": "integer", "minimum": 1, "maximum": 128},
                        "markdown": {"type": "string", "minLength": 1, "maxLength": 1600},
                        "final": {"type": "boolean"}}}
}


def publish(sections):
    flags = os.O_DIRECTORY | os.O_NOFOLLOW | os.O_RDONLY
    directory = os.open("output", flags)
    try:
        try:
            os.mkdir("result", 0o700, dir_fd=directory)
        except FileExistsError:
            pass
        target = os.open("result", flags, dir_fd=directory)
    finally:
        os.close(directory)
    try:
        tmp = ".report-" + secrets.token_hex(16)
        fd = os.open(tmp, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW, 0o600, dir_fd=target)
        try:
            with os.fdopen(fd, "w", encoding="utf8") as stream:
                json.dump({"reportMarkdown": "\n\n".join(sections)}, stream, ensure_ascii=False)
                stream.flush()
                os.fsync(stream.fileno())
            os.link(tmp, "result.json", src_dir_fd=target, dst_dir_fd=target, follow_symlinks=False)
        finally:
            os.unlink(tmp, dir_fd=target)
    finally:
        os.close(target)


class Report:
    def __init__(self):
        self.parts = []
        self.complete = False

    def append(self, args):
        if not isinstance(args, dict) or set(args) != {"index", "markdown", "final"}:
            raise ValueError("Expected index, markdown and final")
        index, text, final = args["index"], args["markdown"], args["final"]
        if type(index) is not int or type(final) is not bool or not 1 <= index <= 128:
            raise ValueError("Invalid index or final flag")
        if not isinstance(text, str) or not text.strip() or len(text) > 1600:
            raise ValueError("Each section must contain 1 to 1600 characters")
        text.encode("utf8")
        if index <= len(self.parts):
            if text != self.parts[index - 1] or final != (self.complete and index == len(self.parts)):
                raise ValueError("Conflicting section already accepted")
        elif self.complete or index != len(self.parts) + 1 or (index == 128 and not final):
            raise ValueError("Report closed or section out of order")
        else:
            if final:
                publish([*self.parts, text])
            self.parts.append(text)
            self.complete = final
        return {"published": self.complete, "next": None if self.complete else len(self.parts) + 1}


def serve():
    report = Report()
    for line in sys.stdin:
        request = json.loads(line)
        if "id" not in request:
            continue
        response = {"jsonrpc": "2.0", "id": request["id"]}
        method = request.get("method")
        if method == "initialize":
            response["result"] = {"protocolVersion": "2025-03-26", "capabilities": {"tools": {}},
                                  "serverInfo": {"name": "runtime-report", "version": "1"}}
        elif method == "tools/list":
            response["result"] = {"tools": [TOOL]}
        elif method == "ping":
            response["result"] = {}
        elif method == "tools/call" and request["params"].get("name") == TOOL["name"]:
            try:
                result = report.append(request["params"]["arguments"])
                response["result"] = {"content": [{"type": "text", "text": json.dumps(result)}]}
            except (ValueError, KeyError, OSError) as exc:
                reason = str(exc) if type(exc) is ValueError else "Cannot publish; check destination and input"
                response["result"] = {"isError": True, "content": [{"type": "text", "text": reason}]}
        else:
            response["error"] = {"code": -32601, "message": "Unknown method"}
        print(json.dumps(response), flush=True)


if __name__ == "__main__":
    serve()
