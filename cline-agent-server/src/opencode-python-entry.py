"""Compatibility for bare web files from one generated analysis script.

Keep the real cwd for input/, work/ and output/. Only an otherwise denied
creation may establish a new alias. No script retry, overwrite or input grant.
"""
import builtins
import errno
import io
import os
import runpy
import stat
import sys

root = "/workspace"
aliases = {}


def local_open(original):
    def open_file(file, mode="r", *args, **kwargs):
        if not isinstance(file, (str, os.PathLike)) or kwargs.get("opener") is not None or len(args) >= 6:
            return original(file, mode, *args, **kwargs)
        name = os.fspath(file)
        if not isinstance(name, str) or "/" in name or "\\" in name or not name.endswith((".html", ".js", ".mjs", ".css")) or name.startswith(".") or os.getcwd() != root:
            return original(file, mode, *args, **kwargs)
        if name not in aliases:
            try:
                return original(file, mode, *args, **kwargs)
            except OSError as error:
                if (error.errno not in (errno.EROFS, errno.EACCES) or mode[:1] not in ("w", "x", "a")
                        or os.path.lexists(name)):
                    raise

        def pinned(_, flags):
            directory = os.open(root + "/work", os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
            try:
                previous = aliases.get(name)
                if previous is None:
                    flags |= os.O_EXCL | os.O_CREAT
                else:
                    flags &= ~os.O_CREAT
                    if "x" in mode:
                        raise FileExistsError(name)
                fd = os.open(name, (flags & ~os.O_TRUNC) | os.O_NOFOLLOW | os.O_NONBLOCK, 0o600, dir_fd=directory)
                try:
                    info = os.fstat(fd)
                    identity = (info.st_dev, info.st_ino)
                    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or previous not in (None, identity):
                        raise PermissionError("Workspace output changed")
                    if flags & os.O_TRUNC:
                        os.ftruncate(fd, 0)
                    aliases[name] = identity
                    return fd
                except BaseException:
                    os.close(fd)
                    raise
            finally:
                os.close(directory)

        return original("work/" + name, mode, *args, **dict(kwargs, opener=pinned))
    return open_file


def xlsx(frame):
    """Return an Excel workbook in memory. Keep untrusted text as literals."""
    from openpyxl import Workbook
    from openpyxl.cell import WriteOnlyCell
    import pandas as pd

    book = Workbook(write_only=True)
    sheet = book.create_sheet("Data")
    sheet.freeze_panes = "A2"

    def cell(value):
        if isinstance(value, str):
            if len(value) > 32767:
                raise ValueError("Excel cell exceeds 32767 characters")
            literal = WriteOnlyCell(sheet, value=value)
            literal.data_type = "s"
            return literal
        return None if pd.isna(value) else value

    if not 1 <= len(frame.columns) <= 16384 or len(frame) >= 1048576:
        raise ValueError("DataFrame exceeds Excel sheet dimensions")
    sheet.append([cell(str(name)) for name in frame.columns])
    for row in frame.itertuples(index=False, name=None):
        sheet.append([cell(item) for item in row])
    data = io.BytesIO()
    book.save(data)
    return data.getvalue()


def png(frame, x, y, kind="line", title=""):
    """Use the caller's columns and row order. Never select or aggregate data."""
    from matplotlib import pyplot as plt

    data = io.BytesIO()
    fig, ax = plt.subplots(figsize=(10, 5), layout="constrained")
    try:
        frame.plot(x=x, y=y, kind=kind, title=title, ax=ax)
        fig.savefig(data, format="png", dpi=144)
    finally:
        plt.close(fig)
    return data.getvalue()


def workbook_styles():
    # CSS hex literals are unambiguous for opaque RGB. Preserve all native
    # ARGB values, theme indexes and rejection of malformed/ambiguous colors.
    import re
    from copy import copy
    from openpyxl.styles.colors import RGB
    from openpyxl.styles.proxy import StyleProxy
    from openpyxl.styles.styleable import StyleDescriptor
    original = RGB.__set__

    def assign(self, instance, value):
        if isinstance(value, str) and re.fullmatch(r"#[a-fA-F0-9]{6}", value):
            value = value[1:]
        return original(self, instance, value)

    # A cell exposes a read-only proxy. Only detach it at the point of
    # assignment to another cell, never change the source style in place.
    set_style = StyleDescriptor.__set__

    def assign_style(self, instance, value):
        if isinstance(value, StyleProxy):
            value = copy(value)
        return set_style(self, instance, value)

    RGB.__set__ = assign
    StyleDescriptor.__set__ = assign_style


if __name__ == "__main__":
    from types import ModuleType
    exports = ModuleType("runtime_export")
    exports.xlsx, exports.png = xlsx, png
    sys.modules["runtime_export"] = exports
    sys.argv.pop(0)
    builtins.open = local_open(builtins.open)
    io.open = local_open(io.open)
    with open(sys.argv[0], "rb") as source:
        if b"openpyxl" in source.read(2 * 1024 * 1024):
            workbook_styles()
    runpy.run_path(sys.argv[0], run_name="__main__")
