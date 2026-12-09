"""Isolated HTTPS portal and upstream session-validation example."""

import argparse
import json
import secrets
import ssl
import time
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from urllib.parse import urlsplit


ROOT = Path(__file__).resolve().parent
USERS = {"portal-user-a", "portal-user-b", "unbound"}
sessions = {}


class Portal(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def reply(self, status, body=b"", content_type="application/json"):
        self.send_response(status)
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def json(self, status, value):
        self.reply(status, json.dumps(value).encode())

    def credential(self):
        scheme, _, token = self.headers.get("Authorization", "").partition(" ")
        return token if scheme.lower() == "bearer" else ""

    def verify(self):
        session = sessions.get(self.credential())
        if session is None or session["expiresAt"] <= time.time():
            self.json(401, {"active": False})
            return
        self.json(200, session)

    def do_HEAD(self):
        self.reply(204 if self.path == "/fixture/verify" else 404)

    def do_GET(self):
        path = urlsplit(self.path).path
        if path == "/fixture/verify":
            self.verify()
        elif path in {"/", "/portal.js"}:
            file = ROOT / ("portal.html" if path == "/" else "portal.js")
            content_type = "text/html" if path == "/" else "text/javascript"
            self.reply(200, file.read_bytes(), content_type + "; charset=utf-8")
        else:
            self.reply(404)

    def do_POST(self):
        if self.path == "/fixture/verify":
            self.verify()
        elif self.path == "/fixture/logout":
            sessions.pop(self.credential(), None)
            self.reply(204)
        elif self.path == "/fixture/login":
            try:
                size = int(self.headers.get("Content-Length", "0"))
                if not 0 < size <= 1024:
                    raise ValueError()
                body = json.loads(self.rfile.read(size))
                identity, access = body["identity"], body["aiAccess"]
                if identity not in USERS or not isinstance(access, bool):
                    raise ValueError()
            except (ValueError, KeyError, TypeError):
                self.reply(400)
                return
            token = secrets.token_urlsafe(32)
            now = int(time.time())
            for expired in [key for key, session in sessions.items() if session["expiresAt"] <= now]:
                del sessions[expired]
            sessions[token] = {"identity": {"id": identity}, "active": True, "aiAccess": access, "expiresAt": now + 600}
            self.json(200, {"token": token})
        else:
            self.reply(404)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bind", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=18444)
    parser.add_argument("--cert")
    parser.add_argument("--key")
    args = parser.parse_args()
    if bool(args.cert) != bool(args.key):
        parser.error("--cert and --key must be supplied together")
    server = HTTPServer((args.bind, args.port), Portal)
    if args.cert:
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(args.cert, args.key)
        server.socket = tls.wrap_socket(server.socket, server_side=True)
    server.serve_forever()
