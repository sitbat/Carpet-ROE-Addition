"""Compare exported Level.tickBlockEntities after normalizing generated indices."""

import argparse
import difflib
from pathlib import Path
import re
import subprocess
import sys


MIXIN_ORDINAL = re.compile(r"((?:handler|redirect|wrapOperation)\$)[a-z]{3}[0-9]{3}\$")


def read_tick_method(javap, class_file):
    disassembly = subprocess.check_output(
        [javap, "-p", "-c", "-s", str(class_file)], encoding="utf-8", errors="replace"
    )
    instructions = []
    inside = False
    for line in disassembly.splitlines():
        if not inside:
            inside = bool(re.fullmatch(r"  .*\btickBlockEntities\(\);", line))
            continue
        if line.startswith("  ") and not line.startswith("   ") and line.endswith(";"):
            break
        if line.strip() and line != "}":
            symbolic = re.sub(r"#\d+", "#", line.strip())
            instructions.append(MIXIN_ORDINAL.sub(r"\1<id>$", symbolic))
    if not instructions:
        raise ValueError(f"missing tickBlockEntities() in {class_file}")
    return instructions


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("candidates", type=Path, nargs="+")
    parser.add_argument("--javap", default="javap")
    args = parser.parse_args()

    baseline = read_tick_method(args.javap, args.baseline)
    equivalent = True
    for candidate in args.candidates:
        transformed = read_tick_method(args.javap, candidate)
        if transformed == baseline:
            print(f"Level.tickBlockEntities matches: {candidate}")
            continue
        equivalent = False
        print("\n".join(difflib.unified_diff(baseline, transformed, str(args.baseline), str(candidate), lineterm="")))
    return 0 if equivalent else 1


if __name__ == "__main__":
    sys.exit(main())
