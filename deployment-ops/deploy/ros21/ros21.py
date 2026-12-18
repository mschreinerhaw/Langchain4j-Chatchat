#!/usr/bin/python3
"""Local ROS21 operations. The socket protocol carries no paths or commands."""
import argparse
import contextlib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import uuid
import logging

ROOT = Path(os.environ.get("ROS21_ROOT","/opt/ros21"))
STATE = Path("/var/lib/ros21-ops")
STOP = (("worker1", "worker2"), ("node1", "node2", "recovery1", "recovery2"),
        ("studio", "studio-executor", "executor1", "executor2"), ("executor-daemon",))
START = (STOP[3], ("executor1", "executor2", "studio-executor"),
         (*STOP[1], "studio"), STOP[0])
ACTIONS = ("inspect", "stop", "start", "restart", "check", "apply", "rollback")
IDLE = """SELECT count(*) FROM public.agent_task_latest WHERE upper(trim(status)) NOT IN
('SUCCEEDED','SUCCESS','COMPLETED','PARTIAL','PARTIAL_SUCCESS','EMPTY','NO_PRESENTABLE_RESULT',
'INPUT_REQUIRED','COMPLETED_WITH_PARTIAL_EVIDENCE','FAILED','TIMEOUT_CANCELLED','CANCELLED','KILLED','REJECTED')"""


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def read(path):
    return json.loads(path.read_bytes()) if path.is_file() else {}


def save(path, value):
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(value, ensure_ascii=False), encoding="utf-8")
    tmp.replace(path)


@contextlib.contextmanager
def lock(path):
    with path.open("a") as handle:
        try:
            fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise RuntimeError("已有维护任务执行中")
        yield


def stage(archive, digest):
    """Only a host administrator can nominate executable offline media."""
    require(re.fullmatch("[0-9a-f]{64}", digest), "需要可信 SHA-256")
    with tempfile.TemporaryDirectory(dir=STATE) as tmp:
        folder = Path(tmp)
        package = folder/"archive"
        shutil.copyfile(archive, package)
        with package.open("rb") as stream:
            require(hashlib.file_digest(stream, "sha256").hexdigest() == digest, "介质摘要不符")
        with tarfile.open(package, "r:*") as tar:
            for member in tar:
                path = Path(member.name)
                require(not path.is_absolute() and ".." not in path.parts and
                        (member.isreg() or member.isdir()), "介质含非法路径或链接")
                if member.isdir():
                    (folder/path).mkdir(parents=True,exist_ok=True)
                else:
                    (folder/path).parent.mkdir(parents=True,exist_ok=True)
                    with tar.extractfile(member) as src,(folder/path).open("xb") as dest:
                        shutil.copyfileobj(src,dest)
        dirs = list(folder.glob("runtime-os-ros21-hotfix-*"))
        require(len(dirs) == 1 and (dirs[0]/"update.sh").is_file(), "仅支持 ROS21 增量包")
        version = read(dirs[0]/"manifest.json")["revision"]
        require(re.fullmatch("[a-f0-9]{40}", version), "版本无效")
        target = STATE/digest
        if not target.exists():
            dirs[0].rename(target)
        else:
            require(target.is_dir() and not target.is_symlink(), "已登记的介质目录异常")
        save(STATE/"release.json", dict(version=version, digest=digest))
        send(dict(version=version,digest=digest))


def run(*args, timeout=60):
    result = subprocess.run(args, cwd=ROOT, capture_output=True, text=True, timeout=timeout)
    if result.returncode:
        logging.error("exit=%s %s", result.returncode, result.stderr[-2048:])
    require(result.returncode == 0, "命令执行失败，请查看主机维护日志")
    return result.stdout.strip()


def site():
    require(ROOT.resolve() == ROOT, "安装目录不允许使用软链接")
    for name in ("compose.json", "installation.json"):
        file = ROOT/name
        require(file.is_file() and not file.is_symlink() and file.stat().st_uid == 0 and
                not file.stat().st_mode & 0o022, "安装文件缺失或权限不安全")
    project = read(ROOT/"installation.json")["project"]
    config = read(ROOT/"compose.json")
    require(re.fullmatch("[a-z0-9][a-z0-9_-]*", project) and config.get("name",project)==project,
            "Compose 项目不匹配")
    require(all(s in config["services"] for group in START for s in group), "缺少标准执行服务")
    compose = ["docker","compose"]
    require(shutil.which("docker"), "未找到 Docker CLI")
    if subprocess.run(
            compose+["version"], capture_output=True, timeout=10).returncode:
        compose = [next((str(p) for p in [ROOT/"bin/docker-compose",Path("/usr/local/bin/docker-compose"),
                        Path("/usr/bin/docker-compose")] if p.is_file()),"docker-compose")]
    dc = [*compose, "--project-directory", str(ROOT), "-p", project, "-f", "compose.json"]
    run(*dc, "config", "--quiet")
    db = run(*dc, "ps", "-q", "postgresql")
    require(re.fullmatch("[a-f0-9]{12,64}", db), "未找到运行中的 ROS21 数据库，请核对现场项目")
    return dc, db


def idle(db):
    require(run("docker","exec",db,"psql","-XAt","-v","ON_ERROR_STOP=1","-U","postgres",
                "-d","live_runtime_api","-c",IDLE) == "0", "存在未结束任务，请暂停提交并等待任务完成")
    sock = ROOT/"d/strict/run/docker.sock"
    require(sock.resolve()==sock and sock.is_socket(), "无法检查独立执行守护进程")
    require(not run("docker","--host","unix://"+str(sock),"ps","-q"), "仍有运行中的原生 Worker")


PEERS = sum(START[1:], ())


def network_snapshot():
    """Read live kernel namespaces. Docker NetworkMode alone survives API restarts."""
    services = read(ROOT/"compose.json")["services"]
    project = read(ROOT/"installation.json")["project"]
    names = ("api", *PEERS)
    containers = [services[name]["container_name"] for name in names]
    require(all(re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]*", c) for c in containers),
            "Invalid container name")
    # Limit inspect output to runtime fields. Never log application environments.
    fmt = ('{{.Id}} {{.State.Pid}} {{.State.Status}} {{.State.StartedAt}} '
           '{{.HostConfig.NetworkMode}} {{index .Config.Labels "com.docker.compose.project"}} '
           '{{index .Config.Labels "com.docker.compose.service"}} '
           '{{with index .State "Health"}}{{.Status}}{{else}}none{{end}} {{.Image}}')
    result = run("docker","inspect","--type","container","--format",fmt,*containers)
    rows = {}
    for line in result.splitlines():
        cid,pid,status,started,mode,owner,role,health,image = line.split()
        require(owner == project and role in names and role not in rows, "Compose identity mismatch")
        require(status == "running" and int(pid)>0, role+" not running; preserve stop state")
        if role == "api":
            require(health in ("healthy","none"), "API not ready")
        else:
            require(services[role].get("network_mode") == "service:api", "Unexpected topology: "+role)
        rows[role] = (cid,started,os.readlink("/proc/"+pid+"/ns/net"),mode,image)
    require(set(rows)==set(names), "Incomplete network inventory")
    return rows


def stale_peers(rows):
    api = rows["api"]
    return [name for name in PEERS if rows[name][2] != api[2] or rows[name][3] != "container:"+api[0]]


def reconcile(dc, db, step, repair=False):
    before = network_snapshot()
    stale = stale_peers(before)
    if not stale:
        if step is not None:
            step("已确认所有共享服务与 API 网络一致")
        return
    if step is None:
        def step(message):
            print(message,flush=True)
    step("共享网络失效: "+", ".join(stale))
    require(repair, "API network mismatch: "+", ".join(stale))
    services = read(ROOT/"compose.json")["services"]
    for name in stale:
        require(run("docker","image","inspect","--format","{{.Id}}",services[name]["image"])
                == before[name][4], "Image drift: "+name)
    idle(db)
    require(network_snapshot()==before, "Topology changed; retry later")
    # Quiesce admission, then recheck the database and the private Docker daemon.
    # Only recreate stale services. A stopped worker must not be left behind on error.
    workers = STOP[0]
    step("暂停调度并复核在途任务")
    try:
        run(*dc,"stop",*workers,timeout=180)
        idle(db)
        for group in START[1:]:
            affected = [name for name in group if name in stale]
            if not affected:
                continue
            require(run("docker","inspect","--format","{{.Id}} {{.State.StartedAt}}",
                        services["api"]["container_name"])==" ".join(before["api"][:2]),
                    "API restarted during repair")
            step("重建共享网络: "+", ".join(affected))
            run(*dc,"up","-d","--no-deps","--no-build","--pull","never","--force-recreate",
                "--wait","--wait-timeout","240",*affected,timeout=300)
    finally:
        run(*dc,"start",*workers,timeout=180)
    after = network_snapshot()
    require(before["api"]==after["api"] and not stale_peers(after), "API network repair incomplete")
    step("共享网络已恢复")


def lifecycle(action, step):
    step("校验现场项目和服务拓扑")
    dc, db = site()
    if action in ("network-check","network-repair","network-watch"):
        reconcile(dc,db,step,repair=action!="network-check")
        return {}
    if action in ("stop","restart"):
        step("核对在途任务与 Worker")
        idle(db)
        workers = set(run(*dc,"ps","--status","running","--services").splitlines()) & set(STOP[0])
        for i, group in enumerate(STOP):
            step("停止 " + " · ".join(group))
            run(*dc,"stop",*group,timeout=300)
            if i == 0:
                try:
                    idle(db)
                except Exception:
                    if workers:
                        step("停止期间发现任务或检查失败，恢复原运行的 Worker")
                        run(*dc,"start",*sorted(workers),timeout=300)
                    raise
    if action in ("start","restart"):
        step("重新加载 systemd 单元")
        run("systemctl","daemon-reload")
        for group in START:
            step("启动并等待就绪 " + " · ".join(group))
            run(*dc,"up","-d","--no-deps","--pull","never","--wait","--wait-timeout","240",*group,timeout=300)
    running = set(run(*dc,"ps","--status","running","--services").splitlines())
    states = {s:s in running for group in START for s in group}
    if action != "stop" and (action != "inspect" or any(states.values())):
        reconcile(dc,db,step,repair=action in ("start","restart"))
    if action != "inspect":
        require(all(v == (action!="stop") for v in states.values()), "服务最终状态与预期不一致")
    return states


def receipt_path(digest):
    site_id = hashlib.sha256(os.fsencode(ROOT)).hexdigest()
    return STATE/f"{site_id}-{digest}.json"


def update(action, release, job, step):
    digest = release["digest"]
    media = STATE/digest
    receipt = receipt_path(digest)
    record = read(receipt)
    args = ["sh","update.sh",action,"--root",str(ROOT)]
    if action == "rollback":
        backup = Path(record["backup"])
        require(backup.resolve()==backup and backup.parent==ROOT/".runtime-updates"
                and (backup/"applied").exists() and not (backup/"rolled-back").exists(), "回退点无效")
        args.extend(["--backup",str(backup)])
    if action == "apply":
        require(0 <= time.time()-record.get("checked",0) < 1800, "请先在 30 分钟内完成本包预检")
    record.pop("checked",None)
    save(receipt,record)
    step("校验现场项目与已登记的增量包")
    site()
    step({"check":"预检镜像、任务与配置","apply":"备份、离线更新并验证","rollback":"恢复上次成功升级的配置与镜像"}[action])
    log = STATE/(job["id"]+".log")
    with log.open("xb") as out:
        code = subprocess.run(args,cwd=media,stdout=out,stderr=subprocess.STDOUT).returncode
    require(code==0, "更新脚本未成功，请核对维护日志与回退记录")
    if action=="check":
        record["checked"]=int(time.time())
    elif action=="apply":
        record.pop("backup",None)
        with log.open(errors="replace") as lines:
            for line in lines:
                if line.startswith("Local backups and rollback journal: "):
                    record["backup"]=line.split(": ",1)[1].strip()
    else:
        record.pop("backup",None)
    save(receipt,record)


def status():
    release = read(STATE/"release.json")
    job = read(STATE/"latest.json")
    if job.get("status")=="running":
        try:
            with lock(STATE/"lock"):
                job.update(status="failed",error="维护进程已中断，请核对现场状态")
        except RuntimeError:
            pass
    if release:
        receipt=read(receipt_path(release["digest"]))
        release.update(checked=receipt.get("checked",0),rollback=bool(receipt.get("backup")),
                       valid=0 <= time.time()-receipt.get("checked",0) < 1800)
    return dict(job=job,release=release,root=str(ROOT))


def send(data):
    print(json.dumps(data,ensure_ascii=False),flush=True)


def execute(action, actor, expected, web):
    with lock(STATE/"lock"):
        release=read(STATE/"release.json")
        if action in ("check","apply","rollback"):
            require(release and (not web or expected==release["digest"]), "未登记更新包或版本已变化，请刷新")
        job=dict(id=uuid.uuid4().hex,action=action,actor=actor,status="running",steps=[],started=int(time.time()))
        def persist():
            save(STATE/"latest.json",job)
            save(STATE/(job["id"]+".json"),job)
        def step(label):
            job["steps"].append(label)
            persist()
        persist()
        if web:
            try:
                send(dict(id=job["id"]))
            except BrokenPipeError:
                job.update(status="failed",error="客户端已断开，未开始执行")
                persist()
                return 1
        logging.basicConfig(handlers=[logging.FileHandler(STATE/(job["id"]+".log"),delay=True)],level=logging.ERROR)
        try:
            if action in ("check","apply","rollback"):
                update(action,release,job,step)
                if action in ("apply","rollback"):
                    with lock(ROOT/".runtime-updates/.lock"):
                        lifecycle("network-repair",step)
            else:
                with lock(ROOT/".runtime-updates/.lock"):
                    job["services"]=lifecycle(action,step)
            job["status"]="succeeded"
        except Exception as exc:
            job.update(status="failed",error=str(exc) if isinstance(exc,RuntimeError) else "维护异常，请核对主机配置和执行权限")
        finally:
            job["finished"]=int(time.time())
            persist()
        if not web:
            send(job)
            return int(job["status"]!="succeeded")


def main():
    global ROOT
    os.umask(0o077)
    require(os.geteuid()==0,"需要主机管理员权限")
    options=Path("/etc/ros21-ops.env")
    if options.exists():
        require(not options.is_symlink() and options.stat().st_uid==0 and not options.stat().st_mode & 0o022,
                "请检查维护配置文件权限")
        for line in options.read_text().splitlines():
            if line.strip() and not line.startswith("#"):
                key,sep,value=line.partition("=")
                require(sep and key in ("ROS21_ROOT","ROS21_HTTPS_HOSTS"),"非法维护配置项")
                if key=="ROS21_ROOT":
                    ROOT=Path(value)
                else:
                    os.environ[key]=value
    STATE.mkdir(exist_ok=True,mode=0o700)
    parser=argparse.ArgumentParser()
    parser.add_argument("action",choices=(*ACTIONS,"stage","status","socket",
                                         "network-check","network-repair","network-watch"))
    parser.add_argument("archive",nargs="?")
    parser.add_argument("digest",nargs="?")
    args=parser.parse_args()
    web=args.action=="socket"
    actor,action,expected="root",args.action,None
    if web:
        data=json.loads(sys.stdin.buffer.readline(2048))
        action,actor,expected=data["action"],data["actor"],data.get("digest")
        require(action in (*ACTIONS,"status") and re.fullmatch(r"[\w.-]{1,80}",actor),"请求无效")
    if action=="status":
        return send(status())
    if action=="stage":
        with lock(STATE/"lock"):
            return stage(args.archive,args.digest)
    require((ROOT==Path("/opt/ros21") or ROOT.parent==Path("/mnt/disk01/ops/r"))
            and ROOT.resolve()==ROOT and ROOT.is_dir() and ROOT.stat().st_uid==0 and
            not ROOT.stat().st_mode & 0o022,"未找到安全的 ROS21 安装目录")
    work=ROOT/".runtime-updates"
    require(work.resolve()==work,"非法维护目录")
    work.mkdir(exist_ok=True,mode=0o700)
    if action=="network-watch":
        if (ROOT/".network-maintenance").exists():
            return 0
        # Do not replace the operator's latest job with periodic checks.
        with lock(STATE/"lock"), lock(work/".lock"):
            dc,db = site()
            running = set(run(*dc,"ps","--status","running","--services").splitlines())
            if not set(PEERS).intersection(running):
                return 0
            reconcile(dc,db,None,repair=True)
        return 0
    return execute(action,actor,expected,web)


if __name__=="__main__":
    try:
        sys.exit(main())
    except Exception as exc:
        send(dict(error=str(exc) if isinstance(exc,RuntimeError) else "维护请求无效或主机环境不可用"))
        sys.exit(1)
