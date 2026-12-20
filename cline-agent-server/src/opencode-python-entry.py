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


if __name__ == "__main__":
    sys.argv.pop(0)
    builtins.open = local_open(builtins.open)
    io.open = local_open(io.open)
    runpy.run_path(sys.argv[0], run_name="__main__")
