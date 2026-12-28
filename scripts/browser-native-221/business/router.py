"""Only the MCP service mounts control. Each sandbox gets its own socket pair."""
import asyncio as aio
import ipaddress
import json
import os
from pathlib import Path
import secrets
import time
from urllib.parse import urlsplit

ROOT = Path('/run/slots')
CONTROL = Path('/run/control/browser.sock')
PRIVATE = [ipaddress.ip_network(net) for net in ('10.0.0.0/8','172.16.0.0/12','192.168.0.0/16')]


def destination(asset):
    u = urlsplit(asset['url'])
    ip = ipaddress.IPv4Address(asset['siteIp'])
    port = u.port if u.port is not None else (443 if u.scheme == 'https' else 80)
    if (asset.get('dynamicAccess') is not True or u.scheme not in ('http','https')
            or not u.hostname or u.username is not None or u.query or not any(ip in n for n in PRIVATE)
            or (u.scheme == 'http' and asset.get('allowHttp') is not True)
            or port not in (80,443) and port < 1024
            or port in (2375,2376,2379,2380,3306,5432,6379,6443,10250,11211,27017)):
        raise ValueError()
    if all(c in '0123456789.' for c in u.hostname) and u.hostname != str(ip):
        raise ValueError()
    return str(ip), port


async def copy(src, dst):
    while block := await src.read(65536):
        dst.write(block)
        await dst.drain()


class Slot:
    def __init__(self, folder):
        self.folder = folder
        self.asset = self.key = self.target = self.token = None
        self.busy = False
        self.expires = 0
        self.connections = set()

    def release(self):
        self.asset = self.key = self.target = self.token = None
        self.expires = 0
        for c in tuple(self.connections):
            c.close()

    async def tunnel(self, reader, writer):
        peer = None
        jobs = []
        try:
            token = (await aio.wait_for(reader.readline(), 3)).strip()
            if not self.busy or not self.token or not secrets.compare_digest(token,self.token.encode()):
                return
            remote,peer = await aio.wait_for(aio.open_connection(*self.target), 9)
            if not self.busy or not self.token or self.token.encode()!=token:
                return
            self.connections.update((writer,peer))
            jobs = [aio.create_task(copy(reader,peer)),aio.create_task(copy(remote,writer))]
            await aio.wait(jobs,timeout=45,return_when=aio.FIRST_COMPLETED)
        except (OSError, ValueError, aio.TimeoutError):
            pass
        finally:
            for job in jobs:
                job.cancel()
            if jobs:
                await aio.gather(*jobs,return_exceptions=True)
            for c in (writer,peer):
                if c:
                    c.close()
                    self.connections.discard(c)

    async def forward(self, r):
        reader,writer = await aio.open_unix_connection(self.folder/'worker.sock')
        try:
            writer.write(json.dumps([self.token,r],ensure_ascii=False).encode()+b'\n')
            await writer.drain()
            await reader.readexactly(6000001)
            raise ValueError()
        except aio.IncompleteReadError as done:
            return json.loads(done.partial)
        finally:
            writer.close()


slots = []

async def handle(r):
    if r.get('releaseAsset'):
        for s in slots:
            if s.asset == r['releaseAsset']:
                s.release()
                if not s.busy:
                    s.busy = True
                    try:
                        await aio.wait_for(s.forward({'action':'reset'}),3)
                    finally:
                        s.busy = False
        return {'status':'CLOSED'}
    if r.get('health') is True:
        return {'status':'READY' if all((s.folder/'worker.sock').is_socket() for s in slots) else 'STARTING'}
    a = r['asset']
    target = destination(a)
    key = json.dumps([r['owner'],r['template'],r.get('loginScope'),a['id'],a['revision'],
                      r['revision'],a['url'],target,a.get('siteSpki'),a.get('operationMode')],sort_keys=True)
    for s in slots:
        if not s.busy and s.expires <= time.monotonic():
            s.release()
    slot = next((s for s in slots if s.key==key),None)
    if slot and slot.busy:
        return {'status':'BUSY'}
    if r['action']=='open':
        slot = slot or next((s for s in slots if s.key is None),None)
        if not slot:
            return {'status':'BUSY'}
        slot.release()
        slot.asset = a['id']
        slot.key,slot.target,slot.token = key,target,secrets.token_hex(32)
    if not slot:
        return {'status':'CLOSED' if r['action']=='close' else 'OPEN_REQUIRED'}
    slot.busy = True
    try:
        result = await aio.wait_for(slot.forward(r),42)
        if not slot.token:
            await aio.wait_for(slot.forward({'action':'reset'}),3)
            return {'status':'OPEN_REQUIRED'}
        if r['action']=='close' or result.get('status') in ('OPEN_REQUIRED','UNAVAILABLE','ACTION_FAILED'):
            slot.release()
        else:
            slot.expires = time.monotonic()+180
        return result
    except Exception:
        slot.release()
        raise
    finally:
        slot.busy = False
        for c in tuple(slot.connections):
            c.close()


async def control(reader,writer):
    try:
        payload = await aio.wait_for(reader.readline(),5)
        result = await handle(json.loads(payload))
    except Exception:
        result = {'status':'UNAVAILABLE'}
    try:
        writer.write(json.dumps(result,ensure_ascii=False,separators=(',',':')).encode())
        await writer.drain()
    except OSError:
        pass
    finally:
        writer.close()


async def main():
    os.umask(0o077)
    servers=[]
    for folder in sorted(ROOT.iterdir()):
        slot = Slot(folder)
        slots.append(slot)
        servers.append(await aio.start_unix_server(slot.tunnel,folder/'upstream.sock',limit=128))
    if not slots:
        raise RuntimeError('missing slots')
    servers.append(await aio.start_unix_server(control,CONTROL,limit=600000))
    await aio.gather(*(s.serve_forever() for s in servers))

aio.run(main())
