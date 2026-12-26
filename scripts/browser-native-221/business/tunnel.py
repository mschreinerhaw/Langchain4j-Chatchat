"""One configured host and port only. No request parsing or credential handling."""
import os, socket, socketserver, selectors, sys
class Pipe(socketserver.BaseRequestHandler):
    def handle(self):
        try:
            with socket.create_connection((sys.argv[2],int(sys.argv[3])),timeout=10) as peer, selectors.DefaultSelector() as events:
                events.register(self.request,selectors.EVENT_READ,peer)
                events.register(peer,selectors.EVENT_READ,self.request)
                while ready:=events.select(60):
                    for key,_ in ready:
                        data=key.fileobj.recv(65536)
                        if not data:return
                        key.data.sendall(data)
        except OSError:
            return
file=sys.argv[1]
if os.path.exists(file):os.unlink(file)
with socketserver.ThreadingUnixStreamServer(file, Pipe) as server:
    os.chmod(file,0o600)
    server.serve_forever()
