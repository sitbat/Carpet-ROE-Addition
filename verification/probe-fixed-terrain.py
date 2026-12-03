"""Exercise the pinned C2ME terrain journal on a loopback server and private world copy."""

import argparse
import gzip
import hashlib
import io
import json
from pathlib import Path
from queue import Empty, Queue
import re
import shutil
import socket
import struct
import subprocess
import threading
import time
import zlib


class Console:
    def __init__(self, server, launch, log):
        self.events = Queue()
        self.process = subprocess.Popen(launch, cwd=server,
                                        stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                        stderr=subprocess.STDOUT, text=True,
                                        encoding="utf-8", errors="replace")
        self.reader = threading.Thread(target=self._read, args=(log,), daemon=True)
        self.reader.start()

    def _read(self, log):
        with log.open("w", encoding="utf-8") as target:
            for line in self.process.stdout:
                target.write(line)
                target.flush()
                self.events.put(line.strip())
        self.events.put(None)

    def expect(self, pattern, timeout=45):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                line = self.events.get(timeout=max(0.01, deadline - time.monotonic()))
            except Empty:
                break
            if line is None:
                raise RuntimeError(f"Server exited while waiting for {pattern}")
            if re.search(pattern, line):
                return line
        raise TimeoutError(pattern)

    def send(self, command):
        self.process.stdin.write(command + "\n")
        self.process.stdin.flush()

    def command(self, command, pattern):
        self.send(command)
        return self.expect(pattern)

    def stop(self):
        if self.process.poll() is None:
            try:
                self.send("stop")
            except OSError:
                pass
            try:
                self.process.wait(timeout=45)
            except subprocess.TimeoutExpired:
                self.process.terminate()
                self.process.wait(timeout=10)
        self.reader.join(timeout=2)


def prepare(source, run, jars, world):
    run.mkdir(parents=True)
    server = run / "server"
    server.mkdir()
    for name in ("libraries", "versions", "config"):
        path = source / name
        if path.is_dir():
            shutil.copytree(path, server / name)
    shutil.copytree(world or (source / "world"), server / "world",
                    ignore=shutil.ignore_patterns("session.lock", ".roe-baseline.sha256"))
    shutil.copytree(source / ".fabric/server", server / ".fabric/server")
    for name in ("eula.txt", "server.jar"):
        shutil.copy2(source / name, server / name)
    (server / "mods").mkdir()
    for jar in (source / "mods").glob("*.jar"):
        if jar.name.startswith(("c2me-fabric-", "fabric-api-", "fabric-carpet-", "guglecarpetaddition-",
                                "carpet-ams-addition-", "carpet-tis-addition-")):
            shutil.copy2(jar, server / "mods" / jar.name)
    for jar in jars.resolve().glob("*.jar"):
        shutil.copy2(jar, server / "mods" / jar.name)
    launcher, = source.glob("fabric-server-*-launcher.*.jar")
    shutil.copy2(launcher, server / launcher.name)
    properties = (source / "server.properties").read_text(encoding="utf-8")
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    for key, value in (("server-ip", "127.0.0.1"), ("server-port", str(port)), ("online-mode", "false"),
                       ("pause-when-empty-seconds", "0"), ("enable-rcon", "false"), ("enable-query", "false")):
        properties = re.sub(rf"(?m)^{key}=.*$\n?", "", properties).rstrip() + f"\n{key}={value}\n"
    (server / "server.properties").write_text(properties, encoding="utf-8")
    return server, launcher.name


def until_state(console, dimension, x, z, want):
    select = f"execute in {dimension} run roeterrainprobe state {x} {z}"
    deadline = time.monotonic() + 25
    trail = []
    while time.monotonic() < deadline:
        row = console.command(select, r"ROE_TERRAIN_PROBE state")
        if not trail or row.partition("ROE_TERRAIN_PROBE")[2] != trail[-1].partition("ROE_TERRAIN_PROBE")[2]:
            trail.append(row)
        if re.search(want, row):
            return {"last": row, "phases": trail}
        time.sleep(0.055)
    raise AssertionError(trail[-8:])


def read_nbt(data):
    """Independent NBT readback with just the standard Python runtime."""
    with io.BytesIO(data) as stream:
        def scalar(layout):
            return struct.unpack(">" + layout, stream.read(struct.calcsize(">" + layout)))[0]

        def integer():
            return scalar("i")

        def string():
            return stream.read(scalar("H")).decode("utf-8", errors="surrogateescape")

        def value(kind):
            if kind in range(1, 7):
                return scalar("bhiqfd"[kind - 1])
            if kind == 7:
                return stream.read(integer())
            if kind == 8:
                return string()
            if kind == 9:
                subtype, length = scalar("B"), integer()
                return [value(subtype) for _ in range(length)]
            if kind == 10:
                fields = {}
                while subtype := scalar("B"):
                    name = string()
                    fields[name] = value(subtype)
                return fields
            if kind in (11, 12):
                return [scalar("i" if kind == 11 else "q") for _ in range(integer())]
            raise ValueError(f"Unknown NBT tag type {kind}")

        assert scalar("B") == 10
        string()
        result = value(10)
        assert stream.read(1) == b""
        return result


def block_state(data, x, y, z):
    chunk = read_nbt(data)
    assert (chunk["xPos"], chunk["zPos"]) == (x // 16, z // 16)
    states = next(section["block_states"] for section in chunk["sections"] if section["Y"] == y // 16)
    names = [item if isinstance(item, str) else item["Name"] for item in states["palette"]]
    if len(names) == 1:
        return names[0]
    bits = max(4, (len(names) - 1).bit_length())
    index = ((y % 16) * 16 + z % 16) * 16 + x % 16
    per_long = 64 // bits
    return names[(states["data"][index // per_long] >> (index % per_long * bits)) & ((1 << bits) - 1)]


def native_region_block(world, realm, x, y, z):
    chunk_x, chunk_z = x // 16, z // 16
    location = (chunk_x % 32 + chunk_z % 32 * 32) * 4
    region = world / "dimensions/minecraft" / realm / "region" / f"r.{chunk_x // 32}.{chunk_z // 32}.mca"
    with region.open("rb") as stream:
        stream.seek(location)
        sector = int.from_bytes(stream.read(3), "big")
        assert sector != 0
        stream.seek(sector * 4096)
        length, compression = struct.unpack(">IB", stream.read(5))
        assert length > 1
        body = stream.read(length - 1)
    decoders = {1: gzip.decompress, 2: zlib.decompress, 3: bytes}
    return block_state(decoders[compression](body), x, y, z)


def observe_native_fault(console):
    clock_line = r"The (?:game )?time is (\d+)"
    before = console.command("time query gametime", clock_line)
    console.send("roeterrainprobe nativefault")
    fault = console.expect(r"ROE_C2ME_TERRAIN native_failure .*lane=chunk", timeout=20)
    worker = console.expect(r"ROE_TERRAIN_PROBE native_fault_(worker_returned|fixture_failed)", timeout=20)
    assert "worker_returned" in worker
    console.send("roeterrainprobe cut 32 0 after-fault")
    refused = console.expect(r"ROE_TERRAIN_PROBE reject id=after-fault .*Native terrain ownership lost")
    after = console.command("time query gametime", clock_line)
    before_tick = int(re.search(clock_line, before)[1])
    after_tick = int(re.search(clock_line, after)[1])
    assert after_tick > before_tick
    return {"fault": fault, "worker": worker, "refused": refused, "before": before_tick, "after": after_tick}


def exercise(console, run, cancel_only, partial_only):
    result = {}
    x, z = 32, 0
    block_x, block_z = 16 * x + 1, 16 * z + 1
    console.send("roeterrainprobe cut 2048 2048 unowned")
    result["unowned_refusal"] = console.expect(r"ROE_TERRAIN_PROBE reject id=unowned .*no certified version")
    if partial_only:
        dim = "minecraft:the_nether"
        result["partial_read"] = console.command(f"execute in {dim} run roeterrainprobe partial {x} {z}",
                                                 r"ROE_TERRAIN_PROBE partial_read .*success=true")
        result["partial_dropped"] = until_state(console, dim, x, z, r"state=COLD/NON_FULL_SKIPPED holder=absent version=none")
        console.send(f"execute in {dim} run roeterrainprobe cut {x} {z} partial")
        result["partial_refused"] = console.expect(r"ROE_TERRAIN_PROBE reject id=partial .*no certified version")
        result["stats"] = console.command("roeterrainprobe stats", r"ROE_TERRAIN_PROBE stats")
        (run / "evidence.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
        return
    for realm, marker in (("the_nether", "diamond_block"), ("overworld", "gold_block")):
        dim = f"minecraft:{realm}"
        cut_id = realm.replace("_", "-") + "-v1"
        run_in = f"execute in {dim} run"
        force = f"{block_x} {block_z}"
        console.command(f"{run_in} forceload add {force}", r"Marked chunk|No chunks were marked")
        live = until_state(console, dim, x, z, r"state=FULL/[^ ]+ holder=present")
        if cancel_only:
            console.command(f"{run_in} roeterrainprobe armcancel {x} {z}", r"cancel_armed")
            console.command(f"{run_in} forceload remove {force}", r"Unmarked chunk")
            result["cancel_gate"] = console.expect(r"ROE_TERRAIN_PROBE cancel_held", timeout=20)
            console.command("roeterrainprobe reticket", r"cancel_reticketed")
            time.sleep(0.25)
            console.send("roeterrainprobe releasecancel")
            result["cancel_then_resident"] = until_state(console, dim, x, z, r"state=FULL/[^ ]+ holder=present")
            result["cancel_stats"] = console.command("roeterrainprobe stats", r"ROE_TERRAIN_PROBE stats")
            assert re.search(r"cancelled=[1-9]\d*", result["cancel_stats"]), result["cancel_stats"]
            break
        console.command(f"{run_in} setblock {block_x} 100 {block_z} minecraft:{marker}", r"Changed the block")
        if realm == "overworld":
            # This autosave passes through the vanilla ChunkMap.save path with the same C2ME JAR.
            console.command("save-all", r"Saved the game")
            autosave = until_state(console, dim, x, z, r"native-autosave:|native-autosave@")
            result["autosave"] = autosave
            console.command(f"{run_in} setblock {block_x} 100 {block_z} minecraft:emerald_block", r"Changed the block")
        console.command(f"{run_in} forceload remove {force}", r"Unmarked chunk")
        cold = until_state(console, dim, x, z, r"state=COLD/(c2me-dirty-unload|native-clean-certified) holder=absent .*:ready")
        console.send(f"{run_in} roeterrainprobe hold {x} {z} {cut_id}")
        sealed = console.expect(rf"ROE_TERRAIN_PROBE sealed id={cut_id}")
        console.command(f"{run_in} forceload add {force}", r"Marked chunk|No chunks were marked")
        reload = until_state(console, dim, x, z, r"state=FULL/[^ ]+ holder=present")
        expected = "emerald_block" if realm == "overworld" else marker
        native = console.command(f"execute in {dim} if block {block_x} 100 {block_z} minecraft:{expected}", r"Test passed")
        console.command(f"{run_in} setblock {block_x} 100 {block_z} minecraft:lapis_block", r"Changed the block")
        console.command("save-all", r"Saved the game")
        console.send("roeterrainprobe release")
        exported = console.expect(rf"ROE_TERRAIN_PROBE (exported|export_failed) id={cut_id}")
        assert "export_failed" not in exported, exported
        file = run / "server" / "roe-terrain-probe" / f"{cut_id}.nbt"
        old_block = block_state(gzip.decompress(file.read_bytes()), block_x, 100, block_z)
        assert old_block == f"minecraft:{expected}", (old_block, expected)
        console.command(f"{run_in} forceload remove {force}", r"Unmarked chunk")
        result[realm] = {"live": live, "dirty": cold, "seal": sealed, "export": exported,
                         "reload": reload, "native_after_reload": native, "new_live_block": "minecraft:lapis_block",
                         "exported_block": old_block, "exported_sha256": hashlib.sha256(file.read_bytes()).hexdigest()}
        result[realm]["second_drop_sample"] = console.command(f"{run_in} roeterrainprobe state {x} {z}",
                                                              r"ROE_TERRAIN_PROBE state")
    result["stats"] = console.command("roeterrainprobe stats", r"ROE_TERRAIN_PROBE stats")
    (run / "evidence.json").write_text(json.dumps(result, indent=2), encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runtime", type=Path)
    parser.add_argument("run", type=Path)
    parser.add_argument("build", type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--world", type=Path)
    parser.add_argument("--boot-only", action="store_true")
    parser.add_argument("--cancel-only", action="store_true")
    parser.add_argument("--partial-only", action="store_true")
    parser.add_argument("--native-fault", action="store_true")
    args = parser.parse_args()
    server, launcher = prepare(args.runtime, args.run, args.build, args.world)
    launch = [args.java, "-XX:ActiveProcessorCount=6", "-Xms512M", "-Xmx2G", "-Dfile.encoding=UTF-8",
              "-Dhttp.proxyHost=127.0.0.1", "-Dhttp.proxyPort=1", "-Dhttps.proxyHost=127.0.0.1",
              "-Dhttps.proxyPort=1", "-Dcarpet.roe.checkpoint.fixedC2meTerrain=true", "-jar", launcher, "nogui"]
    console = Console(server, launch, args.run / "console.log")
    try:
        console.expect(r"ROE_C2ME_TERRAIN tracking version", timeout=95)
        console.expect(r"Done \([0-9.]+s\)!", timeout=95)
        if args.boot_only:
            print(console.command("roeterrainprobe stats", r"ROE_TERRAIN_PROBE stats"))
        elif args.native_fault:
            evidence = observe_native_fault(console)
            (args.run / "evidence.json").write_text(json.dumps(evidence, indent=2), encoding="utf-8")
        else:
            exercise(console, args.run, args.cancel_only, args.partial_only)
    finally:
        console.stop()
    if not (args.boot_only or args.cancel_only or args.partial_only or args.native_fault):
        evidence_path = args.run / "evidence.json"
        evidence = json.loads(evidence_path.read_text(encoding="utf-8"))
        evidence["native_file_after_stop"] = {}
        for realm in ("the_nether", "overworld"):
            block = native_region_block(server / "world", realm, 513, 100, 1)
            assert block == "minecraft:lapis_block", (realm, block)
            evidence["native_file_after_stop"][realm] = block
        evidence_path.write_text(json.dumps(evidence, indent=2), encoding="utf-8")


if __name__ == "__main__":
    main()
