"""Verify complete resident inventory and detached terrain on a private 26.3 server."""

import argparse
import gzip
import importlib.util
import json
from pathlib import Path
import shutil
import time

spec = importlib.util.spec_from_file_location("terrain_probe", Path(__file__).with_name("probe-fixed-terrain.py"))
probe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)

DIMENSIONS = {"minecraft:overworld": "emerald_block", "minecraft:the_nether": "diamond_block"}
X, Y, Z = 518, 105, 6


def try_active(console, seconds=20):
    end = time.monotonic() + seconds
    attempt = 0
    records = []
    while time.monotonic() < end:
        attempt += 1
        name = f"cut-{attempt}"
        row = console.command(f"roeterrainprobe active {name} 750", rf"ROE_TERRAIN_ACTIVE (sealed|reject) id={name} ")
        records.append(row)
        if " sealed " in row:
            return name, records
        time.sleep(0.1)
    raise AssertionError(records)


def read_cut(server, cut, dimension, x, z):
    namespace, name = dimension.split(":", 1)
    return gzip.decompress((server / "roe-terrain-active" / cut / namespace / name / f"{x // 16}_{z // 16}.nbt").read_bytes())


def run(source, folder, jars, java, lighting):
    server, launcher = probe.prepare(source, folder, jars, None)
    if lighting is not None:
        shutil.copy2(lighting, server / "mods" / lighting.name)
    command = [java, "-Xms512m", "-Xmx2048m", "-Dcarpet.roe.checkpoint.fixedC2meTerrain=true",
               "-jar", launcher, "nogui"]
    console = probe.Console(server, command, folder / "console.log")
    try:
        console.expect("Done ", timeout=90)
        for dimension, block in DIMENSIONS.items():
            console.send(f"execute in {dimension} run forceload add 512 0")
            probe.until_state(console, dimension, 32, 0, r"state=FULL/.*holder=present")
            console.command(f"execute in {dimension} run setblock {X} {Y} {Z} minecraft:{block}",
                            r"Changed the block|Could not set the block")
            console.command(f"execute in {dimension} run setblock {X + 1} {Y} {Z} minecraft:chest",
                            r"Changed the block|Could not set the block")
            console.command(f'execute in {dimension} run item replace block {X + 1} {Y} {Z} container.0 with minecraft:{block} 3',
                            r"Replaced [0-9]+ slot")
            if lighting is not None:
                console.command(f"execute in {dimension} run setblock {X} {Y + 1} {Z} minecraft:sea_lantern",
                                r"Changed the block")

        if lighting is not None:
            time.sleep(0.3)

        cut, records = try_active(console)
        for dimension in DIMENSIONS:
            console.command(f"execute in {dimension} run setblock {X} {Y} {Z} minecraft:lapis_block",
                            r"Changed the block")
            console.command(f"execute in {dimension} run item replace block {X + 1} {Y} {Z} container.0 with minecraft:lapis_lazuli 7",
                            r"Replaced [0-9]+ slot")
            if lighting is not None:
                console.command(f"execute in {dimension} run setblock {X} {Y + 1} {Z} minecraft:air", r"Changed the block")
        done = console.command("roeterrainprobe exportactive", rf"ROE_TERRAIN_ACTIVE exported id={cut} ")
        confirmed = {}
        for dimension, expected in DIMENSIONS.items():
            data = read_cut(server, cut, dimension, X, Z)
            state = probe.block_state(data, X, Y, Z)
            assert state == f"minecraft:{expected}", (dimension, state)
            chunk = probe.read_nbt(data)
            chest = next(item for item in chunk["block_entities"] if (item["x"], item["y"], item["z"]) == (X + 1, Y, Z))
            first = next(item for item in chest["Items"] if item["Slot"] == 0)
            assert (first["id"], first["count"]) == (f"minecraft:{expected}", 3), (dimension, first)
            confirmed[dimension] = {"block": state, "chest": first, "nativeLastUpdate": chunk["LastUpdate"]}
            if lighting is not None:
                assert chunk["isLightOn"] == 1
                light_y = Y + 1
                section = next(part for part in chunk["sections"] if part["Y"] == light_y // 16)
                index = ((light_y % 16) * 16 + Z % 16) * 16 + X % 16
                value = section["BlockLight"][index // 2] >> (index % 2 * 4) & 15
                assert value == 15, (dimension, value)
                confirmed[dimension]["archivedLanternLight"] = value

        console.command("execute in minecraft:the_nether run roeterrainprobe armcancel 32 0", "cancel_armed")
        console.send("execute in minecraft:the_nether run forceload remove 512 0")
        console.expect(r"cancel_held dimension=minecraft:the_nether pos=\[32, 0\]")
        blocked = console.command("roeterrainprobe active transition 750", r"ROE_TERRAIN_ACTIVE reject id=transition")
        assert "C2ME terrain or light is in transition" in blocked
        console.send("roeterrainprobe releasecancel")
        cold = probe.until_state(console, "minecraft:the_nether", 32, 0, r"state=COLD/.*holder=absent")
        assert not (server / "roe-terrain-active/transition").exists()

        return {"cut": cut, "attempts": records, "export": done, "data": confirmed, "blocked": blocked, "cold": cold}
    finally:
        console.stop()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runtime", type=Path)
    parser.add_argument("run", type=Path)
    parser.add_argument("jars", type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--lighting", type=Path)
    options = parser.parse_args()
    result = run(options.runtime.resolve(), options.run.resolve(), options.jars, options.java, options.lighting)
    (options.run / "result.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
