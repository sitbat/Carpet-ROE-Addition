"""Summarize server-thread execution samples, GC, and allocation samples for a tick window."""

import argparse
from collections import Counter
from datetime import datetime
import json
from pathlib import Path
import re
import subprocess
import sys


TICK = "net.minecraft.world.level.Level.tickBlockEntities"
EVENTS = (
    "jdk.ExecutionSample",
    "jdk.NativeMethodSample",
    "jdk.GarbageCollection",
    "jdk.ObjectAllocationSample",
)


def timestamp_ms(value):
    return datetime.fromisoformat(value).timestamp() * 1000


def duration_ms(value):
    match = re.fullmatch(r"PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?", value)
    if match is None:
        raise ValueError(f"unexpected JFR duration: {value}")
    hours, minutes, seconds = (float(part or 0) for part in match.groups())
    return ((hours * 60 + minutes) * 60 + seconds) * 1000


def stack_methods(event):
    frames = (event.get("stackTrace") or {}).get("frames", [])
    return [f"{frame['method']['type']['name']}.{frame['method']['name']}".replace("/", ".") for frame in frames]


def summarize_recording(events, start_ms, end_ms):
    java = Counter()
    native = Counter()
    gc = Counter()
    allocations = Counter()
    ticker_leaves = Counter()

    for event in events:
        values = event["values"]
        stamp = timestamp_ms(values["startTime"])
        if stamp < start_ms or stamp > end_ms:
            continue
        if event["type"] == "jdk.GarbageCollection":
            gc["events"] += 1
            gc["pause_ms"] += duration_ms(values["sumOfPauses"])
            continue

        thread = values.get("sampledThread") or values.get("eventThread") or {}
        server_thread = thread.get("javaName") == "Server thread"
        if event["type"] == "jdk.ObjectAllocationSample":
            allocations["all_thread_events"] += 1
            allocations["all_thread_weight_bytes"] += values["weight"]
            if server_thread:
                allocations["server_thread_events"] += 1
                allocations["server_thread_weight_bytes"] += values["weight"]
            continue
        if not server_thread:
            continue

        counts = java if event["type"] == "jdk.ExecutionSample" else native
        counts["server_thread"] += 1
        methods = stack_methods(values)
        if TICK not in methods:
            continue
        counts["tick_block_entities"] += 1
        if methods:
            ticker_leaves[methods[0]] += 1
        arraylist_remove = "java.util.ArrayList$Itr.remove" in methods or "java.util.ArrayList.fastRemove" in methods
        roe_remove = "dev.roe.carpet.addition.collection.BlockEntityTickerList.removeAt" in methods
        arraycopy = "java.lang.System.arraycopy" in methods
        counts["arraylist_remove"] += int(arraylist_remove)
        counts["roe_remove"] += int(roe_remove)
        counts["arraycopy"] += int(arraycopy)
        counts["arraylist_remove_with_arraycopy"] += int(arraylist_remove and arraycopy)
        counts["roe_remove_with_arraycopy"] += int(roe_remove and arraycopy)

    return {
        "window_ms": round(end_ms - start_ms, 3),
        "execution_samples": dict(java),
        "native_samples": dict(native),
        "gc": {"events": gc["events"], "pause_ms": round(gc["pause_ms"], 3)},
        "allocation_samples": dict(allocations),
        "top_ticker_stack_leaves": ticker_leaves.most_common(12),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("recording", type=Path)
    parser.add_argument("--start-ms", type=float, required=True)
    parser.add_argument("--end-ms", type=float, required=True)
    parser.add_argument("--jfr", default="jfr")
    args = parser.parse_args()
    if args.start_ms >= args.end_ms:
        parser.error("start must precede end")

    command = [args.jfr, "print", "--json", "--events", ",".join(EVENTS), "--stack-depth", "32", str(args.recording)]
    result = subprocess.run(command, check=True, capture_output=True, encoding="utf-8")
    events = json.loads(result.stdout)["recording"]["events"]
    print(json.dumps(summarize_recording(events, args.start_ms, args.end_ms), indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
