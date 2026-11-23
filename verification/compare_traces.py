"""Validate and compare exact, ordered server traces with wall time excluded."""

import argparse
from collections import Counter
from dataclasses import dataclass
import hashlib
from itertools import zip_longest
from pathlib import Path
import re
import sys

from inspect_ticks import read_ticks


DEFAULT_TICKS = {"trace": 130, "dupe": 245, "checkpoint": 32, "resume": 125}
COLUMNS = {"tick", "epoch_ms", "duration_ns", "resident_callbacks", "state"}
EVENT_COLUMNS = {"block": 4, "neighbor": 6, "piston": 4, "tnt_spawn": 3, "tnt_explode": 3}
SWITCH_MESSAGE = re.compile(r"ROE verification hot switch preserved lists and iterators: (true|false)\b")


@dataclass(frozen=True)
class Trace:
    snapshots: list[str]
    events: list[str]
    counts: Counter
    b36_ticks: int
    tnt_ticks: int


def digest(lines):
    result = hashlib.sha256()
    for line in lines:
        result.update((line + "\n").encode("utf-8"))
    return result.hexdigest()


def read_trace(path, scenario, expected_ticks):
    rows = read_ticks(path)
    if len(rows) != expected_ticks:
        raise ValueError(f"{path}: expected {expected_ticks} ticks, got {len(rows)}")
    for row in rows:
        if (set(row) != COLUMNS or not (row["resident_callbacks"] or "").isdecimal()
                or not re.match(r"^[0-9a-f]{1,16}(?: |$)", row["state"] or "")):
            raise ValueError(f"{path}: malformed snapshot at tick {row['tick']}")
    snapshots = ["\t".join((row["tick"], row["resident_callbacks"], row["state"])) for row in rows]

    event_path = path.with_name(path.name + ".events.tsv")
    events = event_path.read_text(encoding="utf-8").splitlines()
    counts = Counter()
    records = []
    previous = -1
    for index, event in enumerate(events, start=1):
        fields = event.split("\t")
        if len(fields) < 2 or len(fields) != EVENT_COLUMNS.get(fields[1]):
            raise ValueError(f"{event_path}:{index}: malformed event")
        tick = int(fields[0])
        if not 0 <= tick < expected_ticks or tick < previous:
            raise ValueError(f"{event_path}:{index}: event tick is out of scope or out of order")
        counts[fields[1]] += 1
        previous = tick
        records.append(fields)

    b36_ticks = sum(" B36[" in row["state"] for row in rows)
    tnt_ticks = sum(" TNT[" in row["state"] for row in rows)
    if min(counts["block"], counts["neighbor"], b36_ticks, tnt_ticks) < 1:
        raise ValueError(f"{path}: required block, neighbor, B36 or TNT evidence is missing")

    expected_spawns = {"trace": 1, "dupe": 2, "checkpoint": 1, "resume": 0}[scenario]
    expected_explosions = {"trace": 1, "dupe": 2, "checkpoint": 0, "resume": 1}[scenario]
    if (counts["tnt_spawn"], counts["tnt_explode"]) != (expected_spawns, expected_explosions):
        raise ValueError(f"{path}: expected {expected_spawns} TNT spawns and {expected_explosions} explosions, "
                         f"got {counts['tnt_spawn']} and {counts['tnt_explode']}")

    if scenario in ("trace", "dupe"):
        start_ticks = {"false": set(), "true": set()}
        for fields in records:
            if fields[1] != "piston":
                continue
            motion = fields[3].split(",", 5)
            if len(motion) != 6 or motion[1] not in start_ticks:
                raise ValueError(f"{path}: malformed piston event at tick {fields[0]}")
            if motion[3:5] == ["0.0", "0.0"]:
                start_ticks[motion[1]].add(fields[0])
        if any(len(ticks) < 2 for ticks in start_ticks.values()):
            raise ValueError(f"{path}: expected at least two piston extensions and retractions")
    if scenario == "dupe":
        last_spawn = max(int(fields[0]) for fields in records if fields[1] == "tnt_spawn")
        if not any(fields[1] == "block" and fields[3].split("[", 1)[0] == "Block{minecraft:tnt}"
                   and int(fields[0]) >= last_spawn for fields in records):
            raise ValueError(f"{path}: missing return of the TNT source block after priming")
    if scenario == "checkpoint":
        if " B36[" not in rows[-1]["state"] or " TNT[" not in rows[-1]["state"]:
            raise ValueError(f"{path}: checkpoint did not contain both B36 and live TNT")
    elif " B36[" in rows[-1]["state"] or " TNT[" in rows[-1]["state"]:
        raise ValueError(f"{path}: B36 or TNT is still active in the final snapshot")
    if scenario == "resume" and (" B36[" not in rows[0]["state"] or " TNT[" not in rows[0]["state"]):
        raise ValueError(f"{path}: resume did not begin with loaded B36 and live TNT")

    return Trace(snapshots, events, counts, b36_ticks, tnt_ticks)


def compare(label, baseline, candidate):
    for index, (first, second) in enumerate(zip_longest(baseline, candidate), start=1):
        if first != second:
            print(f"First difference in {label} at row {index}", file=sys.stderr)
            print(f"  baseline  {first!r}\n  candidate {second!r}", file=sys.stderr)
            return False
    return True


def report(path, trace):
    print(path)
    print(f"  snapshots {len(trace.snapshots)} SHA-256 {digest(trace.snapshots)}")
    print(f"  events    {len(trace.events)} SHA-256 {digest(trace.events)}")
    counts = ", ".join(f"{name}={trace.counts[name]}" for name in EVENT_COLUMNS)
    print(f"  {counts}, ticks_with_b36={trace.b36_ticks}, ticks_with_tnt={trace.tnt_ticks}")


def validate_switches(path):
    switches = SWITCH_MESSAGE.findall(path.read_text(encoding="utf-8"))
    if switches != ["true", "false", "true", "false", "true"]:
        raise ValueError(f"{path}: expected five ordered hot switches, got {switches}")
    print(f"{path}: verified five hot switches with active and pending lists and iterators preserved")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scenario", choices=DEFAULT_TICKS)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("candidates", type=Path, nargs="+")
    parser.add_argument("--ticks", type=int, help="override the expected number of snapshots")
    parser.add_argument("--hot-switch-log", action="append", type=Path, default=[],
                        help="check switch evidence separately from canonical trace data")
    args = parser.parse_args()
    ticks = args.ticks if args.ticks is not None else DEFAULT_TICKS[args.scenario]
    if ticks < 1:
        parser.error("--ticks must be positive")

    try:
        baseline = read_trace(args.baseline, args.scenario, ticks)
        report(args.baseline, baseline)
        passed = True
        for path in args.candidates:
            candidate = read_trace(path, args.scenario, ticks)
            report(path, candidate)
            states_match = compare("snapshots", baseline.snapshots, candidate.snapshots)
            events_match = compare("ordered events", baseline.events, candidate.events)
            passed = passed and states_match and events_match
        for log in args.hot_switch_log:
            validate_switches(log)
        if passed:
            print(f"Exact snapshots and ordered events match for {args.scenario}")
        return 0 if passed else 1
    except (OSError, KeyError, ValueError, TypeError) as error:
        print(error, file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
