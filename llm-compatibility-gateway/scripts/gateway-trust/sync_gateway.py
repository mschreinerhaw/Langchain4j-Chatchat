"""ROS21 model gateway trust reconciler. Python 3.7+, Docker, no pip."""
import argparse
import base64
import fcntl
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parent
STATE = ROOT / 'state.json'
# Read just the public leaf from inside the selected gateway's network namespace.
# No credentials are sent during certificate discovery. JVM probes verify the peer.
LEAF = """
const tls=require('node:tls');
const port=Number(process.env.HTTPS_PORT||8443);
if(process.env.GATEWAY_HTTP_ONLY==='true')process.exit(2);
const s=tls.connect({host:'127.0.0.1',port,rejectUnauthorized:false},()=>{
 process.stdout.write(s.getPeerCertificate().raw.toString('base64'));s.end();
});
s.setTimeout(5000,()=>s.destroy(Error('timeout')));
"""
PUBLISH = """
const fs=require('node:fs'),path=require('node:path');
const file=path.join(process.env.DATA_DIR||'/app/data','consumer-trust.json');
const tmp=file+'.'+require('node:crypto').randomUUID();
fs.writeFileSync(tmp,fs.readFileSync(0),{flag:'wx',mode:0o600});fs.renameSync(tmp,file);
"""


def docker(*args, **kw):
    return subprocess.run(['docker']+list(args),input=kw.get('data'),stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE,timeout=kw.get('timeout',25),check=True).stdout.decode().strip()


def inspect(name):
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_.-]*',name):
        raise ValueError('invalid container name')
    info = json.loads(docker('inspect','--type','container',name))[0]
    if not info['State']['Running']:
        raise RuntimeError('container stopped')
    return info['Id'],info['State']['StartedAt'],info['State'].get('Health',{}).get('Status')


def check_url(value,allow_http):
    url=urlsplit(value)
    if (url.scheme not in ('https','http') or not url.hostname or url.username is not None or
            url.path!='/v1' or url.query or url.fragment or not url.port or
            any(c.isspace() for c in value)):
        raise ValueError('expected https://host:port/v1')
    if url.scheme=='http':
        if not allow_http:
            raise ValueError('HTTP requires explicit opt-in')
        ip=ipaddress.ip_address(url.hostname)
        if not (ip.is_private and not ip.is_unspecified and not ip.is_link_local and not ip.is_multicast):
            raise ValueError('HTTP requires an explicit private IP address')
    return url


def save(state):
    temp=STATE.with_suffix('.new')
    temp.write_text(json.dumps(state))
    os.replace(str(temp),str(STATE))


def consumer(name,config,der,pin,record):
    cid,start,health=inspect(name)
    if health == 'starting':
        return 'waiting'
    target=docker('exec','-u','0',cid,'mktemp','-d','/tmp/ros-trust-XXXXXXXX')
    if not re.fullmatch('/tmp/ros-trust-[a-zA-Z0-9]+',target):
        raise RuntimeError('unsafe work path')
    try:
        docker('cp',str(ROOT/'GatewayTrust.class'),cid+':'+target+'/GatewayTrust.class')
        docker('exec','-u','0',cid,'chmod','755',target)
        docker('exec','-u','0',cid,'chmod','644',target+'/GatewayTrust.class')
        def probe(install):
            args=['exec','-i']+(['-u','0'] if install else [])
            return docker(*args,cid,'java','-Xms8m','-Xmx64m','-cp',target,'GatewayTrust',
                          config['url'],pin,'install' if install else 'check',config.get('legacy',''),data=der)
        try:
            result=probe(False)
        except subprocess.CalledProcessError:
            if pin=='http':
                return 'unreachable'
            result=probe(True)
            if result=='INSTALLED':
                record.update(pending=start,container=cid)
                result=probe(False)
        if result not in ('TRUSTED','HTTP_READY'):
            return 'failed'
    finally:
        docker('exec','-u','0',cid,'rm','-f',target+'/GatewayTrust.class')
        docker('exec','-u','0',cid,'rmdir',target)
    if record.get('pending')==start and record.get('container')==cid:
        return 'restart_required'
    record.clear()
    return 'http_ready' if pin=='http' else 'trusted'


def sync(config):
    url=check_url(config['url'],config.get('allow_http',False))
    gateway=inspect(config['gateway'])[0]
    report={'url':config['url'],'checkedAt':int(time.time()*1000),'clients':{}}
    state=json.loads(STATE.read_text()) if STATE.exists() else {}
    ok=False
    try:
        if url.scheme=='https':
            der=base64.b64decode(docker('exec',gateway,'node','-e',LEAF),validate=True)
            if not 100<len(der)<65536:
                raise ValueError('invalid certificate')
            pin=hashlib.sha256(der).hexdigest()
            report['fingerprint']=pin
        else:
            der,pin=b'','http'
            docker('exec',gateway,'node','-e',
                   "const e=process.env;if(e.GATEWAY_HTTP_ONLY!=='true'&&e.ENABLE_HTTP_TEST!=='true'&&e.HTTP_MANAGED!=='true')process.exit(2)")
        for role in ('mcp','api'):
            entry=state.setdefault(role,{})
            try:
                status=consumer(config[role],config,der,pin,entry)
            except (subprocess.SubprocessError,ValueError,RuntimeError,OSError) as exc:
                detail=(getattr(exc,'stderr',None) or b'').decode(errors='ignore')
                reason=next((item for item in ('No subject alternative','No name matching','listener mismatch',
                    'custom trust store','trust store changed','CertificateExpiredException','UnknownHostException',
                    'ConnectException','SocketTimeoutException','require enterprise CA provisioning','not ready',
                    'Read-only file system','AccessDeniedException','SSLHandshakeException') if item in detail),type(exc).__name__)
                print(role,'verification failed:',reason,file=sys.stderr)
                status='failed'
            report['clients'][role]=status
            save(state)
        # Roll only receivers whose store changed. Never restart both at once.
        if (config.get('restart_on_change') and all(x in ('trusted','restart_required') for x in report['clients'].values())
                and all(inspect(config[r])[2]=='healthy' for r in ('api','mcp'))):
            for role in ('mcp','api'):
                if report['clients'][role]!='restart_required':
                    continue
                cid,start,health=inspect(config[role])
                if (cid==state[role]['container'] and start==state[role]['pending'] and health=='healthy'
                        and state[role].get('attempted')!=start):
                    state[role]['attempted']=start
                    save(state)
                    docker('restart','-t','45',cid,timeout=90)
                    report['clients'][role]='waiting'
                break
        ok=all(x in ('trusted','http_ready') for x in report['clients'].values())
    finally:
        print(json.dumps(report),flush=True)
        docker('exec','-i',gateway,'node','-e',PUBLISH,data=json.dumps(report).encode())
    return ok


if __name__=='__main__':
    os.umask(0o077)
    parser=argparse.ArgumentParser()
    parser.add_argument('--configure',action='store_true')
    parser.add_argument('--gateway')
    parser.add_argument('--api')
    parser.add_argument('--mcp')
    parser.add_argument('--url')
    parser.add_argument('--legacy',default='')
    parser.add_argument('--restart-on-change',action='store_true')
    parser.add_argument('--allow-http',action='store_true')
    args=parser.parse_args()
    lock=open(str(ROOT/'sync.lock'),'a')
    fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
    settings=ROOT/'config.json'
    if args.configure:
        check_url(args.url,args.allow_http)
        if len({inspect(name)[0] for name in (args.gateway,args.api,args.mcp)})!=3:
            raise ValueError('three distinct containers required')
        if args.legacy and not re.fullmatch('[0-9a-f]{64}',args.legacy):
            raise ValueError('invalid previous certificate fingerprint')
        temp=settings.with_suffix('.new')
        temp.write_text(json.dumps(vars(args)))
        os.replace(str(temp),str(settings))
    sys.exit(0 if sync(json.loads(settings.read_text())) else 2)
