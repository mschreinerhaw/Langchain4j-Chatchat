"""Small Matplotlib export helpers for authorized analysis programs."""
from contextlib import contextmanager
from pathlib import Path
from tempfile import NamedTemporaryFile
from textwrap import fill

from matplotlib.backends.backend_agg import FigureCanvasAgg
from matplotlib.figure import Figure
from matplotlib import rc_context


@contextmanager
def chart_canvas(title, *, width=8, height=4.5, dpi=150, xlabel="", ylabel=""):
    """Create an offline canvas using the worker's preconfigured fonts."""
    if not (0 < width <= 20 and 0 < height <= 20 and 72 <= dpi <= 200):
        raise ValueError("Chart dimensions or resolution exceed the PNG budget")
    with rc_context({
        "axes.spines.top": False,
        "axes.spines.right": False,
        "axes.unicode_minus": False,
        "savefig.facecolor": "white",
    }):
        fig = Figure(figsize=(width, height), dpi=dpi, layout="constrained")
        FigureCanvasAgg(fig)
        ax = fig.subplots()
        ax.set(title=fill(title, width=max(12, int(width * 6))),
               xlabel=xlabel, ylabel=ylabel, axisbelow=True)
        try:
            yield fig, ax
        finally:
            fig.clear()


def save_png(fig, path):
    """Save a populated figure and return its output path."""
    path = Path(path)
    if path.suffix.lower() != ".png":
        raise ValueError("Static report figures must use a .png extension")
    if not any(ax.has_data() for ax in fig.axes):
        raise ValueError("No plotted data to export")
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = NamedTemporaryFile(dir=path.parent, prefix=".chart-", suffix=".tmp", delete=False)
    temporary_path = Path(temporary.name)
    try:
        with temporary:
            fig.savefig(temporary, format="png")
        temporary_path.replace(path)
    finally:
        temporary_path.unlink(missing_ok=True)
    return path
