from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest


class NativeCodingRunnerTest(unittest.TestCase):
    def test_collects_verified_artifacts_and_diff_through_owner_api(self):
        script = Path(__file__).resolve().parents[1] / 'scripts/native-coding-runner.py'
        files = {'source': b'print("new")\n', 'html': b'<!doctype html>' + b' ' * 3_000_000,
                 'pdf': b'%PDF-fixture'}
        deliveries = [('source', 'project/main.py', 'SOURCE'), ('html', 'output/index.html', 'REPORT'),
                      ('pdf', 'output/index.pdf', 'REPORT')]
        inventory = [dict(path=path, assetId=asset, type=kind, size=len(files[asset]),
                          sha256=hashlib.sha256(files[asset]).hexdigest())
                     for asset, path, kind in deliveries]
        observed = {"submissions": 0}

        class Application(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def send(self, value, binary=False):
                if self.headers.get('Authorization') != 'Bearer fixture-only-token':
                    self.send_error(401)
                    return
                data = value if binary else json.dumps({'code': 200, 'data': value}).encode()
                self.send_response(200)
                self.send_header('Content-Length', str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_POST(self):
                observed["submissions"] += 1
                observed['submitted'] = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
                self.send({'taskId': 'task', 'runId': 'run'})

            def do_GET(self):
                if '/delivery/' in self.path and self.path.endswith('/content'):
                    asset = self.path.split('/')[-2]
                    self.send(files[asset], binary=True)
                elif self.path.endswith('/delivery'):
                    registered = [dict(id=entry['assetId'], size=entry['size'], sha256=entry['sha256'])
                                  for entry in inventory]
                    self.send({'artifacts': registered, 'results': [{'artifacts': inventory}]})
                elif '/events?' in self.path:
                    events = [{'sequence': 7}] if 'afterSequence=0' in self.path else []
                    self.send({'events': events, 'nextSequence': 7})
                elif 'coding-monitor' in self.path:
                    self.send({'sessionId': 'fixture-session'})
                else:
                    self.send({'status': 'COMPLETED'})

        with tempfile.TemporaryDirectory() as folder, ThreadingHTTPServer(('127.0.0.1', 0), Application) as server:
            path = Path(folder)
            (path / 'baseline/project').mkdir(parents=True)
            (path / 'baseline/project/main.py').write_bytes(b'print("old")\n')
            (path / 'objective').write_text('Build and test a program.', encoding='utf-8')
            (path / 'token').write_text('fixture-only-token', encoding='utf-8')
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                run = subprocess.run([sys.executable, str(script), '--origin',
                                      f'http://127.0.0.1:{server.server_port}',
                                      '--token-file', str(path / 'token'), '--instruction', str(path / 'objective'),
                                      '--model', 'fixture-model', '--input-asset', 'asset',
                                      '--max-duration-seconds', '12', '--baseline', str(path / 'baseline'),
                                      '--output', str(path / 'result')], capture_output=True, text=True, timeout=30)
                recovered = subprocess.run([sys.executable, str(script), '--origin',
                                            f'http://127.0.0.1:{server.server_port}',
                                            '--token-file', str(path / 'token'), '--task', 'run/task',
                                            '--output', str(path / 'recovered')], capture_output=True, text=True, timeout=30)
            finally:
                server.shutdown()
                worker.join()
            self.assertEqual(run.returncode, 0, run.stderr)
            self.assertEqual(recovered.returncode, 0, recovered.stderr)
            self.assertEqual(observed["submissions"], 1)
            self.assertEqual(observed['submitted']['maxDurationSeconds'], 12)
            self.assertEqual(observed['submitted']['fileIds'], ['asset'])
            for asset, name, _ in deliveries:
                self.assertEqual((path / 'result/artifacts' / name).read_bytes(), files[asset])
                self.assertEqual((path / 'recovered/artifacts' / name).read_bytes(), files[asset])
            diff = (path / 'result/delivered-source.diff').read_text(encoding='utf-8')
            self.assertIn('-print("old")\n+print("new")', diff)
            self.assertEqual((path / 'result/events.jsonl').read_text(encoding='utf-8').splitlines(),
                             ['{"sequence": 7}'])
            for receipt in (path / 'result').glob('*.json'):
                self.assertNotIn('fixture-only-token', receipt.read_text(encoding='utf-8'))


if __name__ == '__main__':
    unittest.main()
