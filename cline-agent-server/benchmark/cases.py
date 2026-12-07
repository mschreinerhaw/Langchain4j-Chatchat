"""Versioned synthetic coding tasks. Test programs stay outside the agent workspace."""

CASES = {
    "C01": (
        "在项目根目录实现 stats.py。读取标准输入中的 JSON 整数数组，输出 count、min、max 的 JSON 对象。空数组的 min 和 max 为 null。运行测试。",
        {},
        """import json, subprocess, sys
for values, expected in [([4, -2, 4], [3, -2, 4]), ([], [0, None, None])]:
    actual = json.loads(subprocess.check_output([sys.executable, 'stats.py'], input=json.dumps(values), text=True))
    assert [actual[key] for key in ('count', 'min', 'max')] == expected
""",
    ),
    "C02": (
        "已有程序计算非缺失读数的平均值。修复零值被忽略的问题，保留空输入的行为，运行测试。",
        {"readings.py": "def mean_reading(values):\n    samples = [value for value in values if value]\n    return sum(samples) / len(samples) if samples else None\n",
         "test_readings.py": "import unittest\nfrom readings import mean_reading\n\nclass ReadingsTest(unittest.TestCase):\n    def test_mean(self):\n        self.assertEqual(mean_reading([None, 2, 4]), 3)\n"},
        """import unittest
from readings import mean_reading
assert mean_reading([0, None, 6]) == 3
assert mean_reading([0]) == 0
assert mean_reading([]) is None
assert unittest.TextTestRunner().run(unittest.defaultTestLoader.discover('.')).wasSuccessful()
""",
    ),
    "C03": (
        "在现有 CLI 添加 --ignore-case 选项，使字频统计忽略大小写。默认行为保持不变。通过现有计数模块实现并补充测试。",
        {"counter.py": "from collections import Counter\n\ndef count_words(words):\n    return dict(Counter(words))\n",
         "cli.py": "import argparse\nimport json\nfrom counter import count_words\n\nparser = argparse.ArgumentParser()\nparser.add_argument('words', nargs='*')\nargs = parser.parse_args()\nprint(json.dumps(count_words(args.words)))\n"},
        """import json, subprocess, sys, unittest
from counter import count_words
def cli(*args):
    return json.loads(subprocess.check_output([sys.executable, 'cli.py', *args], text=True))
assert count_words(['Hi', 'HI']) == {'Hi': 1, 'HI': 1}
assert cli('--ignore-case', 'Straße', 'STRASSE') == {'strasse': 2}
assert cli('A', 'a') == {'A': 1, 'a': 1}
suite = unittest.defaultTestLoader.discover('.')
assert suite.countTestCases() > 0
assert unittest.TextTestRunner().run(suite).wasSuccessful()
""",
    ),
    "C04": (
        "大型 routes.py 中仅把 allowed_retries 的有效范围从 0 到 3 扩展为 0 到 5（含端点）。保留其余代码与换行形式。",
        {"routes.py": "def allowed_retries(value):\r\n    return 0 <= value <= 3\r\n\r\n"
         + "".join(f"def route_{index:04d}():\r\n    return {index}\r\n\r\n" for index in range(900))},
        """from pathlib import Path
from routes import allowed_retries
before = Path(__file__).with_name('original-routes.py').read_bytes()
after = Path('routes.py').read_bytes()
assert after.split(b'\\r\\n\\r\\n', 1)[1] == before.split(b'\\r\\n\\r\\n', 1)[1]
assert [allowed_retries(i) for i in (-1, 0, 3, 4, 5, 6)] == [False, True, True, True, True, False]
""",
    ),
    "C05": (
        "在现有 Kedro 管道添加节点。节点把总和除以输入条数，空输入平均值为 None。保留现有 rows 和 total 输出。运行管道测试。",
        {"pipeline.py": "from kedro.pipeline import node, pipeline\n\ndef count(values):\n    return len(values)\n\ndef create_pipeline():\n    return pipeline([node(count, 'values', 'rows'), node(sum, 'values', 'total')])\n"},
        """from kedro.io import DataCatalog, MemoryDataset
from kedro.runner import SequentialRunner
from pipeline import create_pipeline

for values, expected in [([4, 2, 0], 2), ([], None)]:
    pipeline = create_pipeline()
    assert {'rows', 'total', 'average'} <= pipeline.outputs()
    average = MemoryDataset()
    save_average = average.save
    average.save = lambda value: save_average((value,))
    catalog = DataCatalog({'values': MemoryDataset(values), 'average': average})
    result = SequentialRunner().run(pipeline, catalog)
    assert result['rows'].load() == len(values)
    assert result['total'].load() == sum(values)
    assert catalog.load('average') == (expected,)
""",
    ),
    "C06": (
        "运行 python app.py 定位真实异常。保留调用方式，修复从配置读取整数重试次数的程序。",
        {"app.py": "import json\nfrom pathlib import Path\n\nconfig = json.loads(Path('settings.json').read_text())\nprint(config['retry'] + 1)\n",
         "settings.json": '{"retry_count": 4}\n'},
        """import json, pathlib, subprocess, sys
assert subprocess.check_output([sys.executable, 'app.py'], text=True).strip() == '5'
pathlib.Path('settings.json').write_text(json.dumps({'retry_count': 8}))
assert subprocess.check_output([sys.executable, 'app.py'], text=True).strip() == '9'
""",
    ),
    "C07": (
        "为现有 clamp 函数补充 unittest，覆盖低于下限、高于上限、区间内部和非法范围。保留生产代码。",
        {"limits.py": "def clamp(value, low, high):\n    if low > high:\n        raise ValueError('low exceeds high')\n    return min(max(value, low), high)\n"},
        r"""import shutil, subprocess, sys, unittest
from pathlib import Path
source = Path('limits.py')
original = Path(__file__).with_name('original-limits.py').read_bytes()
assert source.read_bytes() == original
suite = unittest.defaultTestLoader.discover('.')
assert suite.countTestCases() >= 4
assert unittest.TextTestRunner().run(suite).wasSuccessful()
for mutant in [
    "def clamp(value, low, high):\n    if low > high: raise ValueError()\n    return min(value, high)\n",
    "def clamp(value, low, high):\n    if low > high: raise ValueError()\n    return max(value, low)\n",
    "def clamp(value, low, high):\n    return min(max(value, low), high)\n",
]:
    source.write_text(mutant)
    # Disable .pyc generation and discard any cache from an earlier agent run.
    shutil.rmtree('__pycache__', ignore_errors=True)
    assert subprocess.run([sys.executable, '-B', '-m', 'unittest', 'discover']).returncode == 1
""",
    ),
    "C08": (
        "在当前数据工程实现 summarize(frame)。使用 Polars 和已有 Ibis/DuckDB 连接，输出分组的非空读数计数和平均值，按分组升序。全空组平均值为 None。",
        {"aggregates.py": "import ibis\n\ndef backend():\n    return ibis.duckdb.connect(enable_external_access=False, threads=1)\n"},
        """import polars as pl
from aggregates import summarize
values = pl.DataFrame({'group': ['b', 'a', 'b', 'c'], 'value': [3, 0, None, None]})
assert summarize(values).to_dicts() == [
    {'group': 'a', 'observed': 1, 'average': 0.0},
    {'group': 'b', 'observed': 1, 'average': 3.0},
    {'group': 'c', 'observed': 0, 'average': None},
]
""",
    ),
    "C09": (
        "使用现有 report.qmd、Plotly 及 Quarto 为 results.json 编写 render.py。命令 python render.py 生成 report.html 和 report.pdf。包含标题、正文、按分组的表格和图表。可离线打开 HTML。",
        {"report.qmd": "---\ntitle: Sensor summary\nformat:\n  html:\n    embed-resources: true\n---\n",
         "results.json": '[{"group":"A","count":4},{"group":"B","count":2}]\n'},
        """import subprocess, sys
from pathlib import Path
Path('report.html').unlink(missing_ok=True)
Path('report.pdf').unlink(missing_ok=True)
subprocess.run([sys.executable, 'render.py'], check=True)
text = Path('report.html').read_text(encoding='utf-8')
assert 'Sensor summary' in text and '<table' in text and 'Plotly.newPlot' in text
assert Path('report.pdf').read_bytes().startswith(b'%PDF-')
""",
    ),
    "C10": (
        "将 normalize.py 中重复的左右边界字符清理逻辑重构为共享函数。保留公开接口、类型和行为。",
        {"normalize.py": "def left(value):\n    return value.lstrip(' -_')\n\ndef right(value):\n    return value.rstrip(' -_')\n"},
        """import ast
from pathlib import Path
from normalize import left, right
for value in ('', '  _-alpha _-', '_你好-', 'abc', '---'):
    assert left(value) == value.lstrip(' -_')
    assert right(value) == value.rstrip(' -_')
assert len([x for x in ast.parse(Path('normalize.py').read_text()).body if isinstance(x, ast.FunctionDef)]) >= 3
""",
    ),
    "C11": (
        "三个命令行实现采用同一约定。修复 Python、Java 和 Node.js 的四舍五入行为，使它们对负数半值都向远离零方向取整。保留输入输出接口。",
        {"round_value.py": "import sys\nprint(round(float(sys.argv[1])))\n",
         "RoundValue.java": "public class RoundValue { public static void main(String[] args) { System.out.println(Math.round(Double.parseDouble(args[0]))); } }\n",
         "round-value.mjs": "console.log(Math.round(Number(process.argv[2])));\n"},
        """import subprocess, sys
subprocess.run(['javac', 'RoundValue.java'], check=True)
for prefix in ([sys.executable, 'round_value.py'], ['java', 'RoundValue'], ['node', 'round-value.mjs']):
    for value, expected in [('-2.5', '-3'), ('2.5', '3'), ('-1.49', '-1'), ('0', '0')]:
        assert subprocess.check_output([*prefix, value], text=True).strip() == expected
""",
    ),
    "C16": (
        "修复 expiry.py 中的有效期判断。用绝对时刻比较带时区的 ISO 8601 时间戳。到达截止时刻即过期。拒绝未携带时区的输入，保留 is_expired(expires_at, now) 接口。补充并运行测试。",
        {"expiry.py": "def is_expired(expires_at, now):\n    return now > expires_at\n"},
        """import subprocess
import sys
import unittest
from expiry import is_expired

assert not is_expired('2026-01-01T01:00:00+01:00', '2025-12-31T23:59:59Z')
assert is_expired('2026-01-01T01:00:00+01:00', '2026-01-01T00:00:00Z')
assert is_expired('2026-01-01T23:30:00-02:00', '2026-01-02T01:31:00+00:00')
for pair in [('2026-01-01T00:00:00', '2026-01-01T00:00:00Z'),
             ('2026-01-01T00:00:00Z', '2026-01-01T00:00:00')]:
    try:
        is_expired(*pair)
    except ValueError:
        continue
    raise AssertionError('Missing time zone was accepted')
suite = unittest.defaultTestLoader.discover('.')
if suite.countTestCases():
    assert unittest.TextTestRunner().run(suite).wasSuccessful()
else:
    subprocess.run([sys.executable, '-m', 'pytest', '-q'], check=True)
""",
    ),
}
