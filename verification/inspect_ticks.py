"""Report tick timing or compare ordered world traces from the verification mod."""

import argparse
import csv
import difflib
import json
import math
from pathlib import Path
from statistics import mean
import sys


def read_ticks(path):
    with path.open(encoding="utf-8", newline="") as file:
        ticks = list(csv.DictReader(file, delimiter="\t"))
    if not ticks or any(int(row["tick"]) != index for index, row in enumerate(ticks)):
        raise ValueError(f"missing or out-of-order ticks: {path}")
    return ticks


def summarize(ticks):
    ms = sorted(int(row["duration_ns"]) / 1_000_000 for row in ticks)
    return {
        "ticks": len(ticks),
        "start_ms": int(ticks[0]["epoch_ms"]),
        "end_ms": int(ticks[-1]["epoch_ms"]) + int(ticks[-1]["duration_ns"]) / 1_000_000,
        "mean_mspt": round(mean(ms), 4),
        "p95_mspt": round(ms[math.ceil(0.95 * len(ms)) - 1], 4),
    }


def compare_trace(baseline, candidate):
    def read_state(path):
        return [f"{row['tick']}\t{row['resident_callbacks']}\t{row['state']}" for row in read_ticks(path)]

    def read_events(path):
        event_path = path.with_name(path.name + ".events.tsv")
        return event_path.read_text(encoding="utf-8").splitlines()

    passed = True
    for label, read in [("tick state", read_state), ("ordered events", read_events)]:
        expected, actual = read(baseline), read(candidate)
        if actual != expected:
            passed = False
            diff = list(difflib.unified_diff(expected, actual, str(baseline), str(candidate), lineterm=""))
            print(f"Mismatch in {label}:")
            print("\n".join(diff[:40]))
        else:
            print(f"Matched {len(expected)} rows of {label}: {candidate}")
    return passed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("file", type=Path)
    parser.add_argument("--compare", type=Path, nargs="+")
    args = parser.parse_args()
    if args.compare:
        results = [compare_trace(args.file, candidate) for candidate in args.compare]
        return 0 if all(results) else 1
    print(json.dumps(summarize(read_ticks(args.file)), indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
