"""Verify the pinned V6 acceptance corpus on an already installed Linux image."""
import json
from pathlib import Path
import subprocess
import sys

root = Path(__file__).resolve().parents[1]
adaptive = len(sys.argv)>2
image = sys.argv[2] if adaptive else 'llm-compatibility-gateway:field-auto-7f720fad73bc'
def require(ok, message):
    if not ok:
        raise SystemExit(message)

def check(script):
    return subprocess.check_output([
        'docker','run','--rm','--pull=never','--network','none','--no-healthcheck',
        '-v',str(root/'replay')+':/app/replay:ro',image,'node','replay/'+script+'.mjs'
    ]+(['--adaptive'] if adaptive else []),cwd=root)

def main(directory):
    baseline=json.loads((root/'docs/protocol-assessment.json').read_bytes())
    if adaptive:check('policy')
    check('field-json')
    standard=json.loads(check('check'))
    require(standard['realStandard']==1 and standard['syntheticSSE']==404,'Standard regression')
    check('http')
    matrix=json.loads(check('matrix'))
    totals=[sum(v[k] for v in matrix['profiles'].values()) for k in ('independent','runs','exact')]
    require(not matrix['errors'] and totals==[610,12200,12200],'Corpus or semantic regression')
    require(matrix['summary']['truncated']=={'passed':2099,'total':2099},'Truncation regression')
    report=json.loads(subprocess.check_output([
        sys.executable,str(root/'replay/batches.py'),str(directory),image,'--assess','--gate'
    ]+(['--adaptive'] if adaptive else []),cwd=root))
    require(sorted(x['id'] for x in report['history'])==sorted(x['id'] for x in baseline['history'])
            and report['decisions']==baseline['decisions'],'Changed or incomplete historical corpus')
    variants=report['synthetic']['profiles']
    require(set(variants)==set(baseline['synthetic']['profiles']),'Missing dialect')
    pos=neg=0
    for name,rows in variants.items():
        original=baseline['synthetic']['profiles'][name]
        require(set(rows)==set(original),'Missing test class')
        for label,row in rows.items():
            require(row['positive']==original[label]['positive'] and row['total']==original[label]['total']
                    and row['unexpected']==0,'Unexpected result')
            if row['positive']:
                pos+=row['exact']
            else:
                neg+=row['blocked']
    require((pos,neg)==(180,270),'Variant regression')
    print(json.dumps(dict(image=image,totals=totals,standard=standard,positive=pos,blocked=neg,
                          truncated=matrix['summary']['truncated'],assessment=report),indent=2))

if __name__=='__main__':
    main(Path(sys.argv[1]).resolve())
