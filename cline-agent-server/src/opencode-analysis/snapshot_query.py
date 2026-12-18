"""Recognize a narrow subset of Python queries on immutable Runtime snapshots.

Parse only. This is a duplicate-work heuristic, never an execution permission.
"""
import ast
import re
import sys


def snapshot_query(command):
    # One literal -c argument, no shell interpolation, redirects or pipelines.
    match = re.fullmatch(r"""python3? -c (?:"([^"$\x60\\]+)"|'([^']+)')\s*""", command)
    if not match or len(command) > 16384:
        return False
    code = match.group(1) or match.group(2)
    found = False
    tree = ast.parse(code)
    helpers = {n.name for n in tree.body if isinstance(n, ast.FunctionDef) and not n.decorator_list}
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            if any(n.name not in {"json", "datetime", "re", "math", "collections", "statistics"}
                   or n.asname for n in node.names):
                return False
        elif isinstance(node, ast.Call):
            if any(k.arg is None or k.arg in {"file", "opener"} for k in node.keywords):
                return False
            if isinstance(node.func, ast.Name):
                name = node.func.id
                if name == "open":
                    if len(node.args) != 1 or node.keywords:
                        return False
                    path = node.args[0]
                    if not isinstance(path, ast.Constant) or not isinstance(path.value, str) or not re.fullmatch(
                            r"(?:/workspace/|\./)?input/data/[0-9]+/[A-Za-z0-9_-]+\.jsonl?", path.value):
                        return False
                    found = True
                elif name not in helpers and name not in {"print", "len", "repr", "str", "float", "int", "list", "dict", "tuple",
                                  "sorted", "sum", "min", "max", "round", "range", "enumerate", "chr", "abs"}:
                    return False
            elif isinstance(node.func, ast.Attribute):
                if node.func.attr not in {"loads", "load", "get", "items", "keys", "values", "split",
                                         "strip", "lower", "upper", "find", "startswith", "endswith",
                                         "utcfromtimestamp", "strftime", "read", "readlines", "count"}:
                    return False
            else:
                return False
        elif isinstance(node, ast.FunctionDef) and (node.decorator_list or node.name in {"open", "print"}):
            return False
        elif isinstance(node, ast.Attribute) and node.attr.startswith("_"):
            return False
        elif not isinstance(node, (ast.Module, ast.alias, ast.Assign, ast.Name, ast.Load, ast.Store,
                                   ast.Constant, ast.Expr, ast.If, ast.IfExp, ast.For, ast.Break, ast.Continue,
                                   ast.List, ast.Tuple, ast.Dict, ast.ListComp, ast.comprehension, ast.Subscript,
                                   ast.Slice, ast.Attribute, ast.keyword, ast.Compare, ast.cmpop, ast.BinOp,
                                   ast.operator, ast.BoolOp, ast.boolop, ast.UnaryOp, ast.unaryop, ast.FunctionDef,
                                   ast.arguments, ast.arg, ast.Return)):
            return False
    return found


if __name__ == "__main__":
    try:
        if snapshot_query(sys.stdin.read(16385)):
            print("snapshot")
    except (ValueError, SyntaxError, RecursionError):
        pass
