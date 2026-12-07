"""Check the installed Pyright LSP in an isolated workspace, with no model calls."""
import json
from pathlib import Path
from queue import Queue
import subprocess
from tempfile import TemporaryDirectory
from threading import Thread


def read_replies(stream, inbox):
    while True:
        headers = {}
        while line := stream.readline():
            if line == b"\r\n":
                break
            name, value = line.decode("ascii").split(":", 1)
            headers[name.lower()] = value.strip()
        if not line:
            return
        inbox.put(json.loads(stream.read(int(headers["content-length"]))))


def exercise(command):
    with TemporaryDirectory(prefix="pyright-lsp-smoke-") as directory:
        root = Path(directory)
        definition = root / "catalog.py"
        use = root / "view.py"
        definition.write_text('def label(value: int) -> str:\n    return str(value)\n', encoding="utf-8")
        use.write_text('from catalog import label\n\ncurrent = label(7)\n', encoding="utf-8")
        server = subprocess.Popen(command, cwd=root, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  stderr=subprocess.DEVNULL)
        inbox = Queue()
        Thread(target=read_replies, args=(server.stdout, inbox), daemon=True).start()

        def send(message):
            data = json.dumps({"jsonrpc": "2.0", **message}).encode()
            server.stdin.write(f"Content-Length: {len(data)}\r\n\r\n".encode() + data)
            server.stdin.flush()

        def request(number, method, params):
            send({"id": number, "method": method, "params": params})
            while True:
                reply = inbox.get(timeout=15)
                if reply.get("id") == number and "method" not in reply:
                    if "error" in reply:
                        raise RuntimeError(reply["error"].get("message"))
                    return reply.get("result")
                if "id" in reply and "method" in reply:
                    settings = [None] * len(reply.get("params", {}).get("items", []))
                    send({"id": reply["id"], "result": settings if reply["method"] == "workspace/configuration" else None})

        try:
            initialized = request(1, "initialize", {"processId": None, "rootUri": root.as_uri(), "capabilities": {}})
            send({"method": "initialized", "params": {}})
            for file in (definition, use):
                send({"method": "textDocument/didOpen", "params": {"textDocument": {
                    "uri": file.as_uri(), "languageId": "python", "version": 1,
                    "text": file.read_text(encoding="utf-8"),
                }}})
            position = {"textDocument": {"uri": use.as_uri()}, "position": {"line": 2, "character": 12}}
            matches = request(2, "textDocument/definition", position)
            references = request(3, "textDocument/references", {**position, "context": {"includeDeclaration": True}})
            hover = request(4, "textDocument/hover", position)
            assert any(item.get("uri", item.get("targetUri")) == definition.as_uri() for item in matches)
            assert any(item.get("uri") == use.as_uri() for item in references)
            assert "label" in json.dumps(hover) and "int" in json.dumps(hover)
            request(5, "shutdown", None)
            send({"method": "exit"})
            assert server.wait(timeout=5) == 0
            return {"server": initialized.get("serverInfo"), "crossFileDefinition": True,
                    "references": len(references), "typeHover": True}
        finally:
            if server.poll() is None:
                server.kill()
                server.wait()


if __name__ == "__main__":
    print(json.dumps(exercise(["pyright-langserver", "--stdio"])))
