"""Independent check of downloaded JSON. HTML and authorization checked separately."""
import json
from collections import defaultdict
from pathlib import Path
import sys


def expected(case):
    if case.startswith("excel"):
        result = []
        for offset, name in enumerate(("East", "West")):
            indices = range(1, 11 if case == "excel-follow" else 41)
            amounts = [10*j+offset for j in indices if j % 11]
            result.append([name,len(indices),sum(indices)+offset*len(indices),
                           len(indices)-len(amounts),sum(amounts)])
        return result
    if case == "wide":
        groups = defaultdict(list)
        for i in range(12000):
            if i*3%101 < 20:
                groups[(i*3+1)%101].append((i*3+59)%101)
        return [[k,len(v),sum(v)] for k,v in sorted(groups.items())]
    if case == "join":
        return [["X",2,12],["Y",1,7],["Z",1,4]]
    raise ValueError(case)


if __name__ == "__main__":
    data = json.loads(Path(sys.argv[2]).read_bytes())
    sys.exit(0 if json.dumps(data)==json.dumps(expected(sys.argv[1])) else 1)
