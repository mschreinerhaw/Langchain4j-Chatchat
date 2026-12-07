"""Verify authenticated continuation serialization and selected-asset revocation."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import time
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import ProxyHandler, Request, build_opener
from uuid import uuid4


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('origin')
    parser.add_argument('credentials', type=Path)
    parser.add_argument('evidence', type=Path)
    args = parser.parse_args()
    origin = urlsplit(args.origin)
    if origin.hostname != '127.0.0.1' or origin.port in (None, 18100):
        parser.error('Use an isolated loopback origin')
    os.umask(0o077)
    token = None

    def send(path, body=None, *, method=None, content_type='application/json'):
        headers = {'Content-Type': content_type}
        if token:
            headers['Authorization'] = 'Bearer ' + token
        data = body if isinstance(body, bytes) else None if body is None else json.dumps(body).encode()
        try:
            with build_opener(ProxyHandler({})).open(Request(args.origin + path, data, headers, method=method), timeout=30) as reply:
                envelope = json.load(reply)
                if envelope['code'] != 200:
                    return envelope['code'], None
                return reply.status, envelope['data']
        except HTTPError as err:
            return err.code, None

    def request(path, body=None, **kwargs):
        status, result = send(path, body, **kwargs)
        assert status in (200, 202), (path, status)
        return result

    token = request('/api/v1/enterprise/auth/login', json.loads(args.credentials.read_text(encoding='utf-8')))['token']

    def create(message, assets):
        return request('/api/v1/coding/tasks', {'requestId': uuid4().hex, 'instruction': message,
                       'modelName': 'qwen3.7-plus', 'artifactTypes': ['TEXT'], 'fileIds': assets, 'maxDurationSeconds': 150})

    def routes(turn):
        key = turn['runId'] + '/' + turn['taskId']
        return '/api/v1/coding/tasks/runs/' + key, '/api/v1/coding-monitor/tasks/' + key

    def done(turn):
        run, monitor = routes(turn)
        until = time.monotonic() + 180
        while time.monotonic() < until:
            row = request(monitor)
            status = row['outcome']['status']
            if status == 'COMPLETED':
                assert row['outcome']['executionControl']['executorStopped']
                return row, request(run + '/delivery')
            assert status in ('CREATED','RUNNING'), status
            time.sleep(1)
        raise TimeoutError(turn['taskId'])

    result = {}
    turn = create('Calculate 31 minus 8. Reply only with the integer.', [])
    first, original = done(turn)
    parent, _ = routes(turn)
    prompt = {'instruction': 'Add 5 to the previous answer. Reply only with the integer.', 'maxDurationSeconds': 150}
    submissions = [{**prompt, 'requestId': uuid4().hex} for _ in range(2)]
    with ThreadPoolExecutor(max_workers=2) as pool:
        responses = list(pool.map(lambda payload: send(parent + '/follow-up', payload), submissions))
    result['concurrentStatuses'] = [status for status, _ in responses]
    assert sorted(result['concurrentStatuses']) == [202, 409], result
    index = next(i for i, entry in enumerate(responses) if entry[0] == 202)
    child = responses[index][1]
    result['repeatReusedTask'] = request(parent + '/follow-up', submissions[index])['taskId'] == child['taskId']
    assert result['repeatReusedTask']
    second, latest = done(child)
    result.update(coreSessionId=first['coreSessionId'], newWorkerSession=first['sessionId'] != second['sessionId'])
    assert result['coreSessionId'] == second['coreSessionId'] and result['newWorkerSession']
    assert '23' in json.dumps(original) and '28' in json.dumps(latest) and original == request(parent + '/delivery')
    args.evidence.write_text(json.dumps(result, indent=2), encoding='utf-8')

    marker = 'authorization-check-' + uuid4().hex
    boundary = uuid4().hex
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="revocable.txt"\r\n'
            f'Content-Type: text/plain\r\n\r\n{marker}\r\n--{boundary}--\r\n').encode()
    asset = request('/api/v1/data-science/user-assets', body, content_type='multipart/form-data; boundary=' + boundary)['id']
    asset_path = '/api/v1/data-science/user-assets/' + asset
    try:
        turn = create('Read the supplied revocable.txt. Reply with its single line only.', [asset])
        before, archived = done(turn)
        assert before['canFollowUp'] and marker in json.dumps(archived)
    finally:
        request(asset_path, method='DELETE')
    task_path, _ = routes(turn)
    result['revokedSourceStatus'], _ = send(task_path + '/follow-up', {
        'requestId': uuid4().hex, 'instruction': 'Read the original asset again.', 'maxDurationSeconds': 150})
    result['previousDeliveryUnchanged'] = archived == request(task_path + '/delivery')
    args.evidence.write_text(json.dumps(result, indent=2), encoding='utf-8')
    assert result['revokedSourceStatus'] == 403 and result['previousDeliveryUnchanged'], result


if __name__ == '__main__':
    main()
