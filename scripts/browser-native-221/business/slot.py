"""One disconnected Chromium sandbox. Start a fresh server on every lease."""
import asyncio as aio
import json
import os
from pathlib import Path
import signal
from urllib.parse import urlsplit

child = None
lease = None
lock = aio.Lock()
timer = None
socket = Path('/tmp/session.sock')


async def reset():
    global child, lease
    if child and child.returncode is None:
        try:
            os.killpg(child.pid,signal.SIGKILL)
        except ProcessLookupError:
            pass
        await child.wait()
    child = lease = None
    socket.unlink(missing_ok=True)


async def expire():
    await aio.sleep(182)
    async with lock:
        await reset()


async def serve(token, r):
    global child, lease, timer
    if timer:
        timer.cancel()
    if r.get('action')=='reset' and token is None:
        await reset()
        return b'{"status":"CLOSED"}'
    if r['action']=='open':
        await reset()
        a = r['asset']
        url = urlsplit(a['url'])
        origin = url.scheme+'://'+url.hostname
        if url.port and url.port != (443 if url.scheme=='https' else 80):
            origin += ':'+str(url.port)
        env = dict(os.environ,BROWSER_ORIGIN=origin,BROWSER_LEASE=token,
                   BROWSER_HTTP_ENTRY=a['url'] if url.scheme=='http' else '',
                   BROWSER_SPKI=a.get('siteSpki',''),BROWSER_LOGIN_TTL_SECONDS='0')
        child = await aio.create_subprocess_exec('node','business/server.cjs',
                    env=env,start_new_session=True,stderr=aio.subprocess.DEVNULL)
        lease = token
        for _ in range(100):
            if socket.is_socket():
                break
            await aio.sleep(.05)
    if lease!=token:
        return b'{"status":"OPEN_REQUIRED"}'
    reader,writer = await aio.open_unix_connection(socket)
    try:
        writer.write(json.dumps(r,ensure_ascii=False,separators=(',',':')).encode()+b'\n')
        await writer.drain()
        return await reader.read()
    finally:
        writer.close()
        if r['action']=='close':
            await reset()
        else:
            timer = aio.create_task(expire())


async def worker(reader,writer):
    async with lock:
        try:
            args = json.loads(await aio.wait_for(reader.readline(),4))
            response = await aio.wait_for(serve(*args),42)
        except Exception:
            await reset()
            response = b'{"status":"UNAVAILABLE"}'
        try:
            writer.write(response)
            await writer.drain()
        except OSError:
            pass
        finally:
            writer.close()


async def main():
    os.umask(0o077)
    server = await aio.start_unix_server(worker,'/run/biz/worker.sock',limit=600000)
    await server.serve_forever()


aio.run(main())
