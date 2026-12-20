"""ECharts option builders. Preserve row order and leave aggregation to the caller."""
from dataclasses import dataclass
import hashlib
from pathlib import Path


def echarts_js():
    """Offline classic script including the distribution license header."""
    lib = Path(__file__).with_name("visual").joinpath("echarts.min.js").read_bytes()
    if hashlib.sha256(lib).hexdigest() != "b66b25aeb4df84e33199dc21694014d336d222cbd9deb0e5a7c14bd6aa0d0fd0":
        raise ValueError("Unexpected bundled ECharts build")
    return lib.decode("utf-8")


def echarts_script():
    """An inline HTML script element containing the offline library."""
    return "<script>" + echarts_js() + "</script>"


@dataclass(frozen=True)
class Chart:
    option: dict
    title: str = ""


def custom(option, title=""):
    """A JSON ECharts option. Callbacks and remote assets are not supported."""
    if not isinstance(option, dict):
        raise TypeError("Expected an ECharts option dictionary")
    return Chart(option, title)


def _values(df, key):
    return list(df[key])


def _axis(df, x, y, kind, title, **style):
    keys = [y] if isinstance(y, str) else list(y)
    return Chart(dict(xAxis=dict(type="category", data=_values(df, x)),
                      yAxis=dict(type="value"),
                      series=[dict(name=str(k), type=kind, data=_values(df, k), **style)
                              for k in keys]), title)


def line(df, x, y, title=""):
    return _axis(df, x, y, "line", title, showSymbol=False)


def area(df, x, y, title=""):
    return _axis(df, x, y, "line", title, areaStyle={}, showSymbol=False)


def bar(df, x, y, title=""):
    return _axis(df, x, y, "bar", title)


def stacked_bar(df, x, y, title=""):
    return _axis(df, x, y, "bar", title, stack="total")


def combo(df, x, bar, line, title=""):
    option = _axis(df, x, bar, "bar", title).option
    option["yAxis"] = [dict(type="value"), dict(type="value")]
    option["series"].extend(_axis(df, x, line, "line", title, yAxisIndex=1).option["series"])
    return Chart(option, title)


def pie(df, name, value, title=""):
    pairs = zip(df[name], df[value], strict=True)
    return Chart(dict(series=[dict(type="pie", radius=["36%", "64%"], center=["50%", "53%"],
                                   data=[dict(name=str(n), value=v) for n, v in pairs])]), title)


def scatter(df, x, y, title=""):
    return Chart(dict(xAxis=dict(type="value"), yAxis=dict(type="value"),
                      series=[dict(type="scatter", data=list(zip(df[x], df[y], strict=True)))]), title)


def heatmap(df, x, y, value, title=""):
    xs, ys, values = (_values(df, k) for k in (x, y, value))
    xi, yi = (dict.fromkeys(col) for col in (xs, ys))
    xi, yi = ({v: i for i, v in enumerate(keys)} for keys in (xi, yi))
    data = [[xi[a], yi[b], v] for a, b, v in zip(xs, ys, values, strict=True)]
    return Chart(dict(xAxis=dict(type="category", data=list(xi)),
                      yAxis=dict(type="category", data=list(yi)),
                      visualMap=dict(min=min(values), max=max(values), show=False),
                      series=[dict(type="heatmap", data=data)]), title)


def _range_chart(df, x, keys, kind, title):
    data = list(zip(*(df[k] for k in keys), strict=True))
    return Chart(dict(xAxis=dict(type="category", data=_values(df, x)),
                      yAxis=dict(type="value", scale=True),
                      series=[dict(type=kind, data=data)]), title)


def candlestick(df, x, open, close, low, high, title=""):
    return _range_chart(df, x, [open, close, low, high], "candlestick", title)


def boxplot(df, x, low, q1, median, q3, high, title=""):
    return _range_chart(df, x, [low, q1, median, q3, high], "boxplot", title)


def waterfall(df, x, y, title=""):
    """Signed increments from zero. Split bars at zero for ECharts sign stacking."""
    base, up, down = [], [], []
    total = 0
    for delta in df[y]:
        end = total + delta
        lo, hi = sorted((total, end))
        base.append(max(lo, 0) + min(hi, 0))
        up.append(hi - max(lo, 0) if hi > 0 else None)
        down.append(lo - min(hi, 0) if lo < 0 else None)
        total = end
    series = [dict(type="bar", stack="change", data=base, silent=True,
                   itemStyle=dict(color="transparent"), tooltip=dict(show=False))]
    for values in (up, down):
        series.append(dict(type="bar", stack="change", data=values, tooltip=dict(show=False)))
    return Chart(dict(xAxis=dict(type="category", data=_values(df, x)),
                      yAxis=dict(type="value"), series=series), title)


def radar(indicators, data, title=""):
    return Chart(dict(radar=dict(indicator=indicators, radius="60%"),
                      series=[dict(type="radar", data=data)]), title)


def sankey(nodes, links, title=""):
    return Chart(dict(series=[dict(type="sankey", data=nodes, links=links, right="18%")]), title)


def tree(root, title=""):
    return Chart(dict(series=[dict(type="tree", data=[root], left="15%", right="20%")]), title)
