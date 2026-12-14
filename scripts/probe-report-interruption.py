"""Interrupt a real Python process at four local output checkpoints."""

import csv
from hashlib import sha256
import json
from pathlib import Path
import select
import subprocess
import sys
from tempfile import TemporaryDirectory
import time


PHASES = ("before-compute", "after-compute", "after-png", "during-report")


def worker(phase, root):
    def checkpoint(point):
        if phase == point:
            print(point, flush=True)
            time.sleep(60)

    checkpoint("before-compute")
    with (root / "input.csv").open() as source:
        values = [int(row["amount"]) for row in csv.DictReader(source)]
    (root / "result.json").write_text(json.dumps({"count": len(values), "total": sum(values)}))
    checkpoint("after-compute")

    from matplotlib.backends.backend_agg import FigureCanvasAgg
    from matplotlib.figure import Figure
    from analysis_sdk.reporting import _atomic_output, save_png

    figure = Figure()
    FigureCanvasAgg(figure)
    figure.subplots().bar(range(len(values)), values)
    save_png(figure, root / "sales.png")
    checkpoint("after-png")
    with _atomic_output(root / "report.md") as stream:
        stream.write(b"# Incomplete report\n")
        stream.flush()
        checkpoint("during-report")


def probe(phase):
    with TemporaryDirectory() as temp:
        root = Path(temp)
        (root / "input.csv").write_text("region,amount\nNorth,7\nSouth,16\nNorth,3\n")
        with subprocess.Popen([sys.executable, __file__, phase, temp], text=True, stdout=subprocess.PIPE) as process:
            try:
                ready, _, _ = select.select([process.stdout], [], [], 15)
                if not ready or process.stdout.readline().strip() != phase:
                    raise RuntimeError(f"Python did not reach {phase}")
                expected = {name: sha256((root / name).read_bytes()).hexdigest()
                            for name in ("result.json", "sales.png") if (root / name).is_file()}
            finally:
                process.terminate()
                process.wait(timeout=5)
        assert process.returncode == -15
        assert set(expected) == {
            "before-compute": set(), "after-compute": {"result.json"},
            "after-png": {"result.json", "sales.png"}, "during-report": {"result.json", "sales.png"},
        }[phase]
        for name, digest in expected.items():
            assert sha256((root / name).read_bytes()).hexdigest() == digest
        assert not (root / "report.md").exists()
        if "result.json" in expected:
            assert json.loads((root / "result.json").read_text()) == {"count": 3, "total": 26}
        return {"stage": phase, "exitCode": process.returncode, "verifiedFiles": expected, "unfinishedReportPublished": False}


if __name__ == "__main__":
    if len(sys.argv) > 1:
        worker(sys.argv[1], Path(sys.argv[2]))
    else:
        print(json.dumps([probe(phase) for phase in PHASES], indent=2))
