"""Exercise Java acquisition and Cline continuation through published user APIs."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import time
from urllib.error import HTTPError
from urllib.parse import quote, urlsplit
from urllib.request import ProxyHandler, Request, build_opener
from uuid import uuid4


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('origin')
    p.add_argument('credentials', type=Path)
    p.add_argument('agent')
    p.add_argument('output', type=Path)
    p.add_argument('--allow-production', action='store_true')
    p.add_argument('--resume-task', help='Monitor a published question that was already submitted')
    p.add_argument('--initial-report-mode', choices=('off', 'visual'), default='visual')
    args = p.parse_args()
    origin = urlsplit(args.origin)
    if origin.hostname not in ('127.0.0.1', '::1') or (origin.port == 18100 and not args.allow_production):
        p.error('Use loopback and explicitly select production only after release approval')
    os.umask(0o077)
    args.output.mkdir()
    token = None

    def http(path, value=None, *, raw=False):
        headers = {'Content-Type': 'application/json'}
        if token:
            headers['Authorization'] = 'Bearer ' + token
        body = None if value is None else json.dumps(value).encode()
        req = Request(args.origin + path, body, headers)
        try:
            with build_opener(ProxyHandler({})).open(req, timeout=45) as reply:
                payload = reply.read() if raw else json.load(reply)
                if not raw and payload.get('code') not in (200, 202):
                    return payload.get('code', 500), payload.get('message')
                return reply.status, payload if raw else payload.get('data')
        except HTTPError as error:
            return error.code, None

    def request(path, value=None, *, raw=False):
        status, payload = http(path, value, raw=raw)
        if status not in (200, 202):
            raise RuntimeError(f'{path}: HTTP {status}')
        return payload

    def save(name, data):
        (args.output / (name + '.safe.json')).write_text(json.dumps(data, indent=2), encoding='utf-8')

    token = request('/api/v1/enterprise/auth/login', json.loads(args.credentials.read_text(encoding='utf-8')))['token']
    route = '/api/v1/published-agents/' + quote(args.agent, safe='') + '/questions'
    if args.resume_task:
        status = request(route + '/' + quote(args.resume_task, safe='') + '/status?eventLimit=1')
        submitted = {'taskId': args.resume_task, 'attemptId': status['attemptId']}
    else:
        presentation = '图文' if args.initial_report_mode == 'visual' else 'Markdown '
        submitted = request(route, {
            'question': f'数据分析：使用已授权的 LiveData 测试库 MySQL 模板查询本次连接状态。请用 Python 统计已取得的快照，生成简短{presentation}报告，写清采样时间和限制。不要展示连接明细或敏感信息。',
            'sessionId': str(uuid4()), 'idempotencyKey': str(uuid4()), 'reportMode': args.initial_report_mode,
        })
    run = submitted['attemptId']
    save('submission', {'businessTaskId': submitted['taskId'], 'runId': run})

    def monitor(task):
        return '/api/v1/coding-monitor/tasks/' + run + '/' + task

    def task_route(task):
        return '/api/v1/coding/tasks/runs/' + run + '/' + task

    def wait_turn(task, label):
        until = time.monotonic() + 360
        while time.monotonic() < until:
            data = request(monitor(task))
            status = data['outcome']['status']
            facts = {key: data.get(key) for key in ('taskId', 'sessionId', 'coreSessionId', 'observedRoundId', 'canFollowUp')}
            facts.update(status=status, stopped=data['outcome']['executionControl']['executorStopped'],
                         counters=data['outcome'].get('usage', {}).get('consumed'))
            save(label, facts)
            if status == 'COMPLETED' and facts['stopped']:
                return data
            if status not in ('RUNNING', 'CREATED', 'COMPLETED'):
                raise RuntimeError(f'{label} {status}')
            time.sleep(2)
        raise TimeoutError(label)

    parent = None
    until = time.monotonic() + 360
    while time.monotonic() < until:
        rows = request('/api/v1/coding-monitor/tasks?size=100')['items']
        for row in rows:
            if row['runId'] != run:
                continue
            task = request(monitor(row['taskId']))
            if 'REPORT' in (task.get('artifactTypes') or []):
                parent = task['taskId']
                break
        if parent:
            break
        business = request(route + '/' + submitted['taskId'] + '/status?eventLimit=1')
        if business.get('terminal'):
            save('business-status', {key: business.get(key) for key in ('status', 'terminal', 'canonicalState')})
            raise RuntimeError('Published task ended without a Native report turn')
        time.sleep(2)
    if not parent:
        raise TimeoutError('Published report turn was not created')

    first = wait_turn(parent, 'first')
    assert first.get('canFollowUp'), 'Published report is not eligible for native continuation'
    archived = request(task_route(parent) + '/delivery')
    follow_up = task_route(parent) + '/follow-up'
    base = {'instruction': '使用上一轮已保存的结论和代码，把报告改为离线 HTML，并为汇总增加一张内联 SVG 图。用原工作区数据，不重新取数。将报告放到 output/report/。',
            'artifactTypes': ['REPORT'], 'maxDurationSeconds': 300}
    left, right = ({**base, 'requestId': uuid4().hex} for _ in range(2))
    with ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(lambda body: http(follow_up, body), (left, right)))
    save('concurrency', {'httpStatuses': [status for status, _ in results]})
    assert sorted(status for status, _ in results) == [202, 409], results
    index = next(i for i, result in enumerate(results) if result[0] == 202)
    child = results[index][1]['taskId']
    retry = request(follow_up, (left, right)[index])
    assert retry['taskId'] == child
    save('concurrency', {'httpStatuses': [status for status, _ in results], 'sameRequestReusedTask': True, 'taskId': child})
    second = wait_turn(child, 'second')
    assert first['coreSessionId'] == second['coreSessionId'] and first['sessionId'] != second['sessionId']
    assert archived == request(task_route(parent) + '/delivery')
    artifacts = request(monitor(child) + '/artifacts')['files']
    report = next(item for item in artifacts if item['fileName'].lower().endswith('.html'))
    HTML = request(monitor(child) + '/artifacts/' + report['id'] + '/content?download=true', raw=True)
    assert hashlib.sha256(HTML).hexdigest() == report['sha256']
    (args.output / 'revised-report.private.html').write_bytes(HTML)
    save('result', {'sameCoreSession': True, 'newWorkerSession': True, 'previousDeliveryUnchanged': True,
                    'revisedReportSha256': report['sha256']})


if __name__ == '__main__':
    main()
