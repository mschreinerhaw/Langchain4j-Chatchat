"""Check live stdout and stderr before the native command completes in staging."""
import argparse
import json
import time
from pathlib import Path
from urllib.parse import urlsplit
from urllib.request import ProxyHandler, Request, build_opener
from uuid import uuid4


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('origin')
    parser.add_argument('auth', type=Path)
    parser.add_argument('evidence', type=Path)
    args = parser.parse_args()
    origin = urlsplit(args.origin)
    if origin.hostname != '127.0.0.1' or origin.port in (None, 18100):
        parser.error('Use an isolated loopback origin')
    token = None
    opener = build_opener(ProxyHandler({}))

    def request(path, body=None):
        headers = {'Content-Type': 'application/json'}
        if token:
            headers['Authorization'] = 'Bearer ' + token
        data = None if body is None else json.dumps(body).encode()
        with opener.open(Request(args.origin + path, data, headers), timeout=15) as response:
            envelope = json.load(response)
        assert envelope['code'] == 200, envelope['code']
        return envelope['data']

    token = request('/api/v1/enterprise/auth/login', json.loads(args.auth.read_text()))['token']
    stdout, stderr = ('runtime-stdout-' + uuid4().hex, 'runtime-stderr-' + uuid4().hex)
    script = f"import sys,time; print('{stdout}',flush=True); print('{stderr}',file=sys.stderr,flush=True); time.sleep(24)"
    task = request('/api/v1/coding/tasks', {
        'requestId': 'terminal-probe-' + uuid4().hex, 'modelName': 'qwen3.7-plus',
        'instruction': f'Use the native terminal to execute exactly this Python diagnostic. After it finishes report the exit code.\npython -c "{script}"',
        'fileIds': [], 'artifactTypes': ['TEXT'], 'maxDurationSeconds': 150,
    })
    monitor = '/api/v1/coding-monitor/tasks/' + task['runId'] + '/' + task['taskId']
    observation = {'runId': task['runId'], 'taskId': task['taskId'], 'observedBothBeforeExit': False}
    def record_id(event):
        return (event.get('workbench') or {}).get('recordId')

    deadline = time.monotonic() + 170
    while time.monotonic() < deadline:
        detail = request(monitor)
        events = request(monitor + '/events?afterSequence=0&limit=128')['events']
        started = {record_id(event) for event in events if event.get('nativeEventType') == 'command.started'}
        completed = {record_id(event) for event in events if event.get('nativeEventType') == 'command.completed'}
        command = next((event for event in events if event.get('nativeEventType') == 'command.completed'
                        and stdout in json.dumps(event)), None)
        if command:
            observation['completedEvent'] = {'recordId': record_id(command), 'sequence': command.get('sequence'),
                                             'exitCode': command.get('exitCode')}
        if not observation['observedBothBeforeExit']:
            for record in sorted((started - completed) - {None}):
                path = monitor + '/terminal/' + record + '?stream='
                output = request(path + 'stdout')['text']
                errors = request(path + 'stderr')['text']
                after = request(monitor + '/events?afterSequence=0&limit=128')['events']
                ended = any(record_id(event) == record and event.get('nativeEventType') == 'command.completed' for event in after)
                if stdout in output and stderr in errors and not ended:
                    observation.update(observedBothBeforeExit=True, recordId=record)
        observation['status'] = detail['outcome']['status']
        args.evidence.write_text(json.dumps(observation, indent=2))
        if observation['status'] not in ('CREATED', 'RUNNING'):
            break
        time.sleep(1)
    assert observation['status'] == 'COMPLETED' and observation['observedBothBeforeExit'], observation
    print(json.dumps(observation))


if __name__ == '__main__':
    main()
