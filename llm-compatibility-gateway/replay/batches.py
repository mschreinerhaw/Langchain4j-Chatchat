"""Copy bounded nested ZIP members only into an ephemeral read-only input directory."""
import io
import subprocess
import sys
import tempfile
import tarfile
import zipfile
from pathlib import Path

def run(directory, image, source=False):
    root = Path(__file__).resolve().parents[1]
    (root/'local').mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='batch-',dir=root/'local') as workspace:
        payloads={}
        index = 0
        batch1515='--1515' in sys.argv
        assess="--assess" in sys.argv
        names=sorted(directory.glob("*.zip")) if assess else (['deepseek-v4-flash_1515.zip'] if batch1515 else ['DeepSeek-V4-Flash-0731.zip','deepseek-v4-flash.zip'])
        for name in names:
            path=directory/name if not assess else name
            if path.is_symlink() or path.stat().st_size>32*2**20:
                raise ValueError('Unexpected input')
            with zipfile.ZipFile(path) as z:
                if assess and z.namelist()==['replay.json']:
                    index+=1
                    if index>64 or z.infolist()[0].compress_type!=0 or path.stat().st_size>2**20:
                        raise ValueError('Unexpected replay package')
                    payloads['record-%03d.zip'%index]=path.read_bytes()
                    continue
                for member in z.infolist():
                    if member.is_dir():continue
                    index += 1
                    if index>64 or not member.filename.endswith('.zip') or member.file_size>2**20:
                        raise ValueError('Unexpected batch member')
                    data=z.read(member)
                    with zipfile.ZipFile(io.BytesIO(data)) as child:
                        if child.namelist()!=['replay.json'] or child.infolist()[0].compress_type!=0:
                            raise ValueError('Not a stored replay package')
                    filename='%s-%03d.zip'%('0731' if '0731' in str(name) else 'flash',index)
                    if assess:payloads[filename]=data
                    else:(Path(workspace)/filename).write_bytes(data)
        cmd=['docker','run','--rm','--no-healthcheck','--pull=never','--network','none','--read-only','--memory','512m',
             '-v',str(root/'replay')+':/app/replay:ro']
        if not assess:cmd+=['-v',workspace+':/records:ro']
        if source:cmd+=['-v',str(root/'dist')+':/app/dist:ro']
        if assess and not index:raise ValueError('No records')
        if assess:
            # Only pack generated flat filenames. Never extract a customer archive.
            cmd+=['-i','--tmpfs','/records:rw,noexec,nosuid,nodev,size=70m,mode=1777',image,
                  'sh','-ec','tar -xf - -C /records && exec node replay/customer-replay.mjs /records --batches --assess "$@"','sh']
            if '--gate' in sys.argv:cmd.append('--gate')
            if '--adaptive' in sys.argv:cmd.append('--adaptive')
            if '--continue-task' in sys.argv:
                cmd.append('--continue-task')
                if '--qwen25' in sys.argv:cmd.append('--qwen25')
            with subprocess.Popen(cmd,stdin=subprocess.PIPE) as child:
                with tarfile.open(fileobj=child.stdin,mode='w|') as archive:
                    for filename,content in sorted(payloads.items()):
                        entry=tarfile.TarInfo(filename)
                        entry.size=len(content)
                        archive.addfile(entry,io.BytesIO(content))
                child.stdin.close()
                return child.wait()
        return subprocess.call(cmd+[image,'node','replay/customer-replay.mjs','/records','--batches']+(['--adaptive'] if '--adaptive' in sys.argv else [])+(['--verify-1515' if batch1515 else '--verify-batches'] if '--verify' in sys.argv else []))

if __name__=='__main__':
    sys.exit(run(Path(sys.argv[1]),sys.argv[2],'--source' in sys.argv))
