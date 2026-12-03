"""Create and read a private native stage using the combined fixed C2ME cut."""

import argparse
import gzip
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import shutil
import struct
import time
import zlib

spec = importlib.util.spec_from_file_location("terrain_probe", Path(__file__).with_name("probe-fixed-terrain.py"))
probe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)


def hashes(root):
    result = {}
    for path in root.rglob("*"):
        if path.is_file() and path.name != "session.lock":
            with path.open("rb") as stream:
                result[path.relative_to(root)] = hashlib.file_digest(stream, "sha256").hexdigest()
    return result


def gametime(console):
    row = console.command("time query gametime", r"The game time is [0-9]+ tick")
    return int(re.search(r"The game time is ([0-9]+) tick", row)[1])


def slot_nbt(root, lane):
    path = root / "dimensions" / "minecraft" / "overworld" / lane / "r.1.0.mca"
    with path.open("rb") as stream:
        slot = stream.read(4)
        assert isinstance(slot, bytes) and len(slot) == 4
        offset = int.from_bytes(slot[:3], "big")
        assert offset >= 2
        stream.seek(offset * 4096)
        length, encoding = struct.unpack(">IB", stream.read(5))
        payload = stream.read(length - 1)
    return probe.read_nbt({1: gzip.decompress, 2: zlib.decompress, 3: bytes}[encoding](payload))


def cold_check(source, folder, jars, java, world, checkpoint):
    server, launcher = probe.prepare(source, folder, jars, world)
    sidecar = server / "world/data/roe-online-backup-checkpoint.dat"
    marker = server / "world/data/roe-restart-checkpoint.dat"
    if checkpoint:
        sidecar.rename(marker)
    else:
        sidecar.unlink(missing_ok=True)
    command = [java, "-Xms512m", "-Xmx2048m", "-Dcarpet.roe.checkpoint.fixedC2meTerrain=true",
               "-jar", launcher, "nogui"]
    console = probe.Console(server, command, folder / "console.log")
    try:
        console.expect("Done ", timeout=90)
        lines = {}
        if checkpoint:
            lines["continuation"] = console.expect(r"Checkpoint restored; resuming world simulation", timeout=90)
            assert not marker.exists()
        for dimension, marker in (("minecraft:overworld", "emerald_block"), ("minecraft:the_nether", "diamond_block")):
            console.send(f"execute in {dimension} run forceload add 512 0")
            probe.until_state(console, dimension, 32, 0, r"state=FULL/.*holder=present")
            lines[dimension] = console.command(f"execute in {dimension} if block 518 105 6 minecraft:{marker}",
                                               r"Test passed")
        lines["scoreboard"] = console.command("scoreboard players get Fixture roe_cut", r"Fixture has 12")
        receipt = list((server / "world/data").glob("roe-restart-checkpoint-consumed-*.dat"))
        assert bool(receipt) == checkpoint, receipt
        return lines
    finally:
        console.stop()


def run(source, folder, jars, java, checkpoint, cold_nether, sealed_startup):
    server, launcher = probe.prepare(source, folder, jars, None)
    stage = server / "roe-native-stage" / "point" / "world"
    shutil.copytree(server / "world", stage, ignore=shutil.ignore_patterns("session.lock"))
    before = hashes(stage)
    assert before == hashes(server / "world")
    command = [java, "-Xms512m", "-Xmx2048m", "-Dcarpet.roe.checkpoint.fixedC2meTerrain=true",
               "-Dcarpet.roe.checkpoint.fixedC2meAux=true",
               f"-Dcarpet.roe.onlineCheckpoint.fixedC2me={str(sealed_startup).lower()}",
               "-jar", launcher, "nogui"]
    console = probe.Console(server, command, folder / "console.log")
    try:
        if sealed_startup:
            baseline_log = console.expect(r"Captured the fixed C2ME startup baseline", timeout=90)
        else:
            baseline_log = None
        console.expect("Done ", timeout=90)
        for dimension, marker in (("minecraft:overworld", "emerald_block"), ("minecraft:the_nether", "diamond_block")):
            console.send(f"execute in {dimension} run forceload add 512 0")
            probe.until_state(console, dimension, 32, 0, r"state=FULL/.*holder=present")
            console.command(f"execute in {dimension} run setblock 518 105 6 minecraft:{marker}", r"Changed the block")
        console.command('summon armor_stand 518.5 106 6.5 {NoGravity:1b,Tags:["roe_native_cut"]}', r"Summoned")
        console.command("setblock 520 105 6 minecraft:bell", r"Changed the block")
        console.command("scoreboard objectives add roe_cut dummy", r"Created new objective")
        console.command("scoreboard players set Fixture roe_cut 12", r"Set.*12")
        if cold_nether:
            console.command("execute in minecraft:the_nether run forceload remove 512 0", r"Unmarked chunk")
            probe.until_state(console, "minecraft:the_nether", 32, 0, r"state=COLD/.*holder=absent")
            time.sleep(.5)
        subcommand = "combinedCheckpoint" if checkpoint else "combined"
        sealed = console.command(f"roeterrainprobe {subcommand} point 750 1200",
                                 r"ROE_NATIVE_COMBINED (sealed|reject) id=point")
        assert " sealed " in sealed, sealed
        tick = int(re.search(r"gt=([0-9]+)", sealed)[1])

        console.command("setblock 518 105 6 minecraft:lapis_block", r"Changed the block")
        console.command("setblock 520 105 6 minecraft:air", r"Changed the block")
        console.command("kill @e[type=minecraft:armor_stand,tag=roe_native_cut]", r"Killed")
        console.command("scoreboard players set Fixture roe_cut 42", r"Set.*42")
        if cold_nether:
            console.send("execute in minecraft:the_nether run forceload add 512 0")
            probe.until_state(console, "minecraft:the_nether", 32, 0, r"state=FULL/.*holder=present")
            console.command("execute in minecraft:the_nether run setblock 518 105 6 minecraft:lapis_block", r"Changed the block")
        progressed = gametime(console)
        assert progressed > tick, (tick, progressed)
        staged = console.expect(r"ROE_NATIVE_COMBINED (staged|stage_failed) id=point")
        assert " staged " in staged, staged
        root = probe.read_nbt(gzip.decompress((stage / "level.dat").read_bytes()))
        assert root["Data"]["Time"] == tick
        sidecar = stage / "data/roe-online-backup-checkpoint.dat"
        assert sidecar.exists() == checkpoint
        if checkpoint:
            tag = probe.read_nbt(gzip.decompress(sidecar.read_bytes()))
            assert tag["save_batch"] == root["Data"]["roe_checkpoint_save_batch"]
        kept = probe.native_region_block(stage, "overworld", 518, 105, 6)
        assert kept == "minecraft:emerald_block", kept
        nether = probe.native_region_block(stage, "the_nether", 518, 105, 6)
        assert nether == "minecraft:diamond_block", nether
        score = probe.read_nbt(gzip.decompress((stage / "data" / "minecraft" / "scoreboard.dat").read_bytes()))
        assert any(row["Name"] == "Fixture" and row["Score"] == 12 for row in score["data"]["PlayerScores"]), score
        entities = slot_nbt(stage, "entities")
        assert any("roe_native_cut" in entity.get("Tags", []) for entity in entities["Entities"]), entities
        poi = slot_nbt(stage, "poi")
        assert any(record["type"] == "minecraft:meeting" for section in poi["Sections"].values()
                   for record in section.get("Records", [])), poi
        result = {"sealed": sealed, "staged": staged, "progressed": progressed,
                  "kept": [kept, nether], "score": 12, "baseline_files": len(before),
                  "checkpoint_marker": (stage / "data/roe-restart-checkpoint.dat").exists(),
                  "startup_baseline": baseline_log}
    finally:
        console.stop()
    if sealed_startup:
        result["remaining_baseline_directories"] = sorted(path.name for path in (server / "roe-native-baselines").iterdir())
    result["normal_boot"] = cold_check(source, folder / "ordinary", jars, java, stage, False)
    if checkpoint:
        result["checkpoint_boot"] = cold_check(source, folder / "continuation", jars, java, stage, True)
    return result


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("runtime", type=Path)
    cli.add_argument("run", type=Path)
    cli.add_argument("jars", type=Path)
    cli.add_argument("--java", default="java")
    cli.add_argument("--checkpoint", action="store_true")
    cli.add_argument("--cold-nether", action="store_true")
    cli.add_argument("--sealed-startup", action="store_true")
    args = cli.parse_args()
    result = run(args.runtime.resolve(), args.run.resolve(), args.jars, args.java,
                 args.checkpoint, args.cold_nether, args.sealed_startup)
    (args.run / "result.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
