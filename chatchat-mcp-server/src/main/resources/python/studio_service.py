"""PID 1 in one private Studio environment. No TCP listener or Docker access."""
import json
import os
import signal
import shutil
import socket
import struct
import socketserver
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler

uid, gid, timeout, limit, idle = map(int, sys.argv[1:])
if os.getpid() != 1 or not uid or os.geteuid() != 0:
    raise SystemExit("Dedicated PID namespace and non-root script identity required")
socket_path = "/control/api.sock"
lock = threading.Lock()
active = None
last_used = time.monotonic()
os.makedirs("/workspace/scripts", exist_ok=True)
os.umask(0o022)


def drain(stream, target):
    while chunk := stream.read(65536):
        if len(target) < limit + 1:
            target.extend(chunk[:limit + 1 - len(target)])


def text(buf):
    return buf[:limit].decode("utf-8", "replace") + ("\n[输出已截断]" if len(buf) > limit else "")


def clear(directory):
    for entry in os.scandir(directory):
        if entry.is_dir(follow_symlinks=False):
            shutil.rmtree(entry.path)
        else:
            os.unlink(entry.path)


def kill_children():
    # This process must be PID 1 of a dedicated private PID namespace.
    try:
        os.kill(-1, signal.SIGKILL)
    except ProcessLookupError:
        pass


def execute(job):
    global active, last_used
    filename = job["file"]
    if not filename.endswith(".py") or "/" in filename or ".." in filename:
        raise ValueError()
    path = "/workspace/scripts/" + filename
    with lock:
        if active is not None or server.retire:
            return {"busy": True}
        with open(path, "x", encoding="utf8") as script:
            script.write(job["source"])
        env = dict(os.environ, CHATCHAT_INPUT_JSON=json.dumps(job["parameters"], ensure_ascii=False),
                   PYTHONDONTWRITEBYTECODE="1", PYTHONUNBUFFERED="1")
        try:
            proc = subprocess.Popen([sys.executable, path], cwd="/workspace", env=env,
                                    user=uid, group=gid, extra_groups=[], stdin=subprocess.DEVNULL,
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        except Exception:
            os.unlink(path)
            raise
        active = {"id": job["id"], "proc": proc, "cancelled": False}
    output, errors = bytearray(), bytearray()
    readers = [threading.Thread(target=drain, args=pair) for pair in
               [(proc.stdout, output), (proc.stderr, errors)]]
    for reader in readers:
        reader.start()
    expired = False
    try:
        proc.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        expired = True
        kill_children()
        proc.wait()
    finally:
        kill_children()
        for reader in readers:
            reader.join(3)
        # Reap orphaned grandchildren before admitting the next job.
        try:
            while os.waitpid(-1, os.WNOHANG)[0]:
                pass
        except ChildProcessError:
            pass
    with lock:
        cancelled = active["cancelled"] and proc.returncode == -9
        try:
            for directory in ("/workspace/scripts", "/workspace/output", "/tmp"):
                clear(directory)
        except OSError:
            server.retire = True
        active = None
        last_used = time.monotonic()
    return {"exit": 137 if cancelled else 124 if expired else proc.returncode,
            "stdout": text(output), "stderr": text(errors), "timeout": expired, "cancelled": cancelled}


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        try:
            size = int(self.headers["Content-Length"])
            if not 0 <= size <= 32 * 1024 * 1024:
                raise ValueError()
            job = json.loads(self.rfile.read(size))
            if self.path == "/v1/run":
                result = execute(job)
            elif self.path == "/v1/stop":
                with lock:
                    ok = bool(active and active["id"] == job["id"] and active["proc"].poll() is None)
                    if ok:
                        active["cancelled"] = True
                        kill_children()
                result = {"accepted": ok}
            elif self.path == "/v1/health":
                result = {"ready": not server.retire}
            else:
                raise ValueError()
        except Exception:
            self.send_error(400)
            return
        body = json.dumps(result, ensure_ascii=False).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


class Server(socketserver.ThreadingMixIn, socketserver.UnixStreamServer):
    retire = False
    timeout = 2

    def verify_request(self, request, address):
        # Only MCP outside this private PID namespace can submit requests. Reject
        # local scripts before creating a handler thread or reading request data.
        request.settimeout(10)
        if struct.unpack("3i", request.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))[0] != 0:
            try:
                request.sendall(b"HTTP/1.0 403 Forbidden\r\nContent-Length: 0\r\n\r\n")
            except OSError:
                pass
            return False
        return True


if os.path.lexists(socket_path):
    os.unlink(socket_path)
with Server(socket_path, Handler) as server:
    # The outer socket directory is only traversable by MCP on the host.
    os.chmod(socket_path, 0o666)
    while not server.retire and (active or time.monotonic() - last_used < idle):
        server.handle_request()
