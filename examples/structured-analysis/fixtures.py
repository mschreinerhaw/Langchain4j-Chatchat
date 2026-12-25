"""Build the synthetic workbook and experimental configurations without submitting tasks."""
import argparse
import json
from pathlib import Path

from openpyxl import Workbook

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("output", type=Path)
args = parser.parse_args()
root = args.output
root.mkdir(parents=True, exist_ok=False)
book=root/'activity.xlsx'
if not book.exists():
 w=Workbook();a=w.active;a.title='Deals';a.append(['trade_id','branch','day','amount','fee'])
 for i in range(1,25):a.append([i,'ABC'[i%3],'2026-07-%02d'%(1+i%4),i*100 if i!=17 else 8600,i*2])
 b=w.create_sheet('Offices');b.append(['branch','region']);b.append(['A','East']);b.append(['B','West']);b.append(['C','East'])
 t=w.create_sheet('Settlement');t.merge_cells('A1:C1');t['A1']='Settlement in CNY';t.append(['trade_id','net','state'])
 for i in range(1,25):t.append([i,(i*100 if i!=17 else 8600)-2*i+(1 if i==6 else 0),'done'])
 w.save(book)
tasks=['按营业部汇总成交金额和手续费（元），比较各部表现。','关联 Deals 与 Offices，按区域统计成交额（元）和成交记录数，检查未匹配营业部。','Settlement 存在合并标题，按交易编号核对结算净额与成交额减手续费，列出差异编号与金额（元）。','探索每日成交额（元）的波动，指出峰值日期及可核实的影响因素，说明局限。']

examples=Path(__file__).resolve().parent
for i,name in enumerate(['branch-performance','region-join','settlement-review','daily-exploration']):
    doc=json.loads((examples/name/'references/analysis.json').read_text(encoding='utf8'))
    for group in 'BCD':
        config=dict(doc)
        if group!='D':
            config['steps']=[step for step in doc['steps'] if not step.get('check')]
        if group=='B':
            config.pop('report')
        (root/f'{group}{i}.analysis.json').write_text(json.dumps(config,ensure_ascii=False,indent=2),encoding='utf8')
    (root/f'question-{i}.txt').write_text('分析附件 activity.xlsx。'+tasks[i]+'生成简洁的离线 HTML 报告，包含核心数据、结论与核对表，桌面验证。如有配套分析配置，使用其适用的计算、排版与核对定义，优先复用系统报告装配，发现问题自主修正。',encoding='utf8')
