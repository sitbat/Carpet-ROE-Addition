"""Run the pinned GCA and AMS owners in real isolated Fabric loopback servers."""

from argparse import ArgumentParser
from contextlib import contextmanager
import hashlib
import importlib.util
import json
from pathlib import Path
import shutil
import socket
import time
from zipfile import ZIP_DEFLATED, ZipFile


HERE = Path(__file__).resolve().parent
SERVER_UTIL = importlib.util.spec_from_file_location("terrain_probe", HERE.parent / "probe-fixed-terrain.py")
terrain = importlib.util.module_from_spec(SERVER_UTIL)
SERVER_UTIL.loader.exec_module(terrain)

GCA = Path("serverconfig/guglecarpetaddition")
AMS = Path("carpetamsaddition")
PINNED = ("c2me-fabric-", "fabric-api-", "fabric-carpet-", "guglecarpetaddition-", "gugle-carpet-addition-",
          "carpet-ams-addition-", "scalablelux-")
AMS_SEED = {"noteblock": {"enabled": False, "time": 200, "range": "1x1", "nextId": 2,
                         "groups": {"default": {"enabled": True, "any": False, "conditions": [
                             {"id": 1, "dx": 0, "dy": 1, "dz": 0, "inverted": False, "block": "minecraft:bone_block"}
                         ]}}}}


def make_probe(runtime, main_jar, output):
    import os
    import subprocess
    from tempfile import TemporaryDirectory
    dependencies = [main_jar.resolve(), runtime / "versions/26.3/server-26.3.jar",
                    *(runtime / "mods").glob("fabric-carpet-*.jar"), *(runtime / "libraries").rglob("*.jar")]
    with TemporaryDirectory(dir=output.parent) as scratch:
        scratch = Path(scratch)
        args = ["--release", "25", "-proc:none", "-encoding", "UTF-8", "-cp",
                os.pathsep.join(str(path) for path in dependencies), "-d", str(scratch),
                *map(str, HERE.glob("*.java"))]
        argfile = scratch / "args.txt"
        argfile.write_text("\n".join('"' + value.replace("\\", "/") + '"' for value in args), encoding="utf-8")
        subprocess.run(["javac", f"@{argfile}"], check=True)
        with ZipFile(output, "w", ZIP_DEFLATED) as jar:
            for entry in scratch.rglob("*.class"):
                jar.write(entry, entry.relative_to(scratch).as_posix())
            for entry in HERE.glob("*.json"):
                jar.write(entry, entry.name)


def prepare(runtime, folder, artifact, probe, welcome=True):
    folder.mkdir(parents=True)
    for name in ("libraries", "versions", ".fabric/server"):
        shutil.copytree(runtime / name, folder / name)
    shutil.copy2(runtime / "server.jar", folder)
    (folder / "mods").mkdir()
    for path in (runtime / "mods").glob("*.jar"):
        if path.name.lower().startswith(PINNED):
            shutil.copy2(path, folder / "mods" / path.name)
    for path in (artifact, probe):
        shutil.copy2(path, folder / "mods" / path.name)
    assert any((folder / "mods").glob("ScalableLux-*.jar"))
    (folder / "world" / AMS).mkdir(parents=True)
    rules = ("allowSpawningOfflinePlayers true\nfakePlayerForceOfflineUUID true\nfakePlayerResident true\n"
             "commandNoteblockChunkloader true\npersistentAmsNoteBlockTickets true\n"
             "commandCustomAntiFireItems true\ncommandCustomCommandPermissionLevel true\n"
             "commandLocationTag true\nwelcomeMessage true\n")
    (folder / "world/carpet.conf").write_text(rules, encoding="utf-8")
    (folder / "world" / AMS / "block_chunkloader.json").write_text(json.dumps(AMS_SEED), encoding="utf-8")
    if welcome:
        (folder / "world" / AMS / "welcomeMessage.json").write_text(
            '{"welcomeMessage":["Fixture native welcome message"]}\n', encoding="utf-8")
    (folder / "eula.txt").write_text("eula=true\n", encoding="utf-8")
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    (folder / "server.properties").write_text(
        f"server-ip=127.0.0.1\nserver-port={port}\nonline-mode=false\nenforce-secure-profile=false\n"
        "enable-rcon=false\nenable-query=false\nlevel-name=world\nlevel-type=minecraft\\:flat\n"
        "view-distance=2\nsimulation-distance=2\nspawn-protection=0\nmax-players=2\n"
        "pause-when-empty-seconds=0\ngenerate-structures=false\n", encoding="utf-8")


@contextmanager
def started(folder, bootstrap):
    launch = ["java", "-XX:ActiveProcessorCount=4", "-Xms320m", "-Xmx1280m", "-Dfile.encoding=UTF-8",
              "-Dcarpet.roe.checkpoint.fixedC2meTerrain=true",
              f"-Droe.fixture.gcaams.bootstrap={str(bootstrap).lower()}",
              "-Dhttp.proxyHost=127.0.0.1", "-Dhttp.proxyPort=1", "-Dhttps.proxyHost=127.0.0.1", "-Dhttps.proxyPort=1",
              "-jar", ".fabric/server/fabric-loader-server-0.20.1-minecraft-26.3.jar", "nogui"]
    console = terrain.Console(folder, launch, folder / "console.log")
    try:
        console.expect(r"Done \([0-9.]+s\)!", 90)
        yield console
    finally:
        console.stop()
        if console.process.returncode != 0:
            raise AssertionError(f"Server exited with {console.process.returncode}")


def query(console, label, mode="normal", result="captured"):
    for _ in range(40):
        console.send(f"roegcaams {label} {mode}")
        line = console.expect(rf"ROE_GCA_AMS (captured|refused) label={label}\b")
        if f"ROE_GCA_AMS {result}" in line:
            return line.partition("ROE_GCA_AMS ")[2]
        if "AMS location tag chunk scans are still pending" not in line:
            break
        time.sleep(.075)
    raise AssertionError(line)


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def wait_until(predicate):
    deadline = time.monotonic() + 6
    while time.monotonic() < deadline:
        try:
            if predicate():
                return
        except (OSError, ValueError, KeyError):
            pass
        time.sleep(.05)
    raise AssertionError("Native fixture did not complete the expected update")


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def clock(console):
    line = console.command("time query gametime", r"The game time is \d+ tick")
    return int(line.split("time is ")[1].split()[0])


def healthy(folder, console):
    result = {"boot": query(console, "boot")}
    assert "files=11 absent=7" in result["boot"], result
    welcome = folder / "evidence/boot" / AMS / "welcomeMessage.json"
    assert read(welcome)["welcomeMessage"] == ["Fixture native welcome message"]
    console.send("player fixturebot spawn")
    console.expect("fixturebot joined the game")
    console.command("loc add at 22 -60 4 in minecraft:overworld cut-location", r"Location cut-location added")
    console.command("bot add fixturebot cut-bot", r"(?i)(added|saved)")
    console.command("bot group create cutgroup", r"(?i)(created|added)")
    console.command("bot group add fixturebot cutgroup", r"(?i)(added|group)")
    console.command("bot controller global set 3 cut-control use once", r"(?i)(controller|updated)")
    console.send("amsloc config marker cutmark")
    console.send("customAntiFireItems add minecraft:stone")
    console.send("customCommandPermissionLevel set say 3")
    path = folder / "world" / AMS / "block_chunkloader.json"
    for rule in ("enabled true", "range 3x3", "time 300"):
        console.send(f"blockChunkloader noteblock {rule}")
    wait_until(lambda: read(path)["noteblock"]["time"] == 300)
    console.command("forceload add 0 0", "Marked chunk")
    console.command("setblock 2 -58 2 minecraft:note_block", "Changed the block")
    console.command("setblock 3 -58 2 minecraft:redstone_block", "Changed the block")
    result["without_bone"] = query(console, "no-bone")
    assert "noteTimeout=0 " in result["without_bone"]
    console.command("setblock 3 -58 2 minecraft:air", "Changed the block")
    console.command("setblock 2 -57 2 minecraft:bone_block", "Changed the block")
    console.command("setblock 3 -58 2 minecraft:redstone_block", "Changed the block")
    result["before"] = query(console, "before", "checkpoint")
    assert "actors=1" in result["before"]
    assert "noteTimeout=300 " in result["before"]
    before = folder / "evidence/before"
    files = list(before.rglob("*.json"))
    previous = {path.relative_to(before).as_posix(): digest(path) for path in files}
    locations = read(before / GCA / "location.json")
    cut_location = next(key for key, row in locations.items() if row["desc"] == "cut-location")
    assert set(read(before / GCA / "residents.json")) == {"fixturebot"}
    assert read(before / AMS / "block_chunkloader.json")["noteblock"]["time"] == 300
    assert read(before / AMS / "location_tags.json")["marker"] == "cutmark"
    assert read(before / AMS / "custom_anti_fire_items.json") == ["minecraft:stone"]
    assert read(before / AMS / "custom_command_permission_level.json")["say"] == 3
    assert read(before / GCA / "bot_group.json")["cutgroup"]
    result["before_bytes"] = previous
    console.send(f"loc remove {cut_location}")
    wait_until(lambda: cut_location not in read(folder / "world" / GCA / "location.json"))
    console.send("bot controller global clear all")
    console.send("bot group remove cutgroup")
    console.send("bot remove fixturebot")
    console.send("player fixturebot kill")
    console.expect(r"fixturebot left the game")
    console.send("blockChunkloader noteblock time 240")
    wait_until(lambda: read(path)["noteblock"]["time"] == 240)
    result["after"] = query(console, "after")
    after = folder / "evidence/after"
    assert cut_location not in read(after / GCA / "location.json")
    assert "cutgroup" not in read(after / GCA / "bot_group.json")
    assert not read(after / GCA / "residents.json")
    assert read(after / AMS / "block_chunkloader.json")["noteblock"]["time"] == 240
    assert previous == {path.relative_to(before).as_posix(): digest(path) for path in files}
    result["older_overlay_immutable"] = True
    return result


def refuse_native_failure(folder, console, target, command, operation, has_file):
    source = folder / "world" / target
    source.parent.mkdir(parents=True, exist_ok=True)
    saved = source.with_suffix(".fixture-held")
    if has_file:
        source.rename(saved)
    source.mkdir()
    try:
        start = clock(console)
        console.send(command)
        raw = console.expect(operation)
        refused = query(console, "fault", result="refused")
        end = clock(console)
        assert end > start, (start, end)
        assert not (folder / "evidence/fault").exists()
    finally:
        source.rmdir()
        if has_file:
            saved.rename(source)
    return {"native_error_seen": bool(raw), "refused": refused, "before": start, "after": end}


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("runtime", type=Path)
    parser.add_argument("artifact", type=Path)
    parser.add_argument("run", type=Path)
    parser.add_argument("--probe", type=Path)
    parser.add_argument("--bootstrap", action="store_true")
    args = parser.parse_args()
    runtime, artifact = args.runtime.resolve(), args.artifact.resolve()
    args.run.mkdir(parents=True)
    probe = args.probe or args.run / "probe.jar"
    if args.probe is None:
        make_probe(runtime, artifact, probe)
    result = {"artifact_sha256": digest(artifact), "probe_sha256": digest(probe)}
    hot = args.run / "gca"
    prepare(runtime, hot, artifact, probe)
    with started(hot, args.bootstrap) as console:
        result["healthy"] = healthy(hot, console)
        result["gca_fault"] = refuse_native_failure(
            hot, console, GCA / "location.json", "loc add at 23 -60 4 in minecraft:overworld fail-location",
            r"Failed to save config file: location.json", True)
        console.command("loc add at 23 -60 4 in minecraft:overworld healthy-after-fault",
                        r"Location healthy-after-fault added")
        result["gca_fault"]["refuses_after_later_success"] = query(console, "later", result="refused")
        old = hot / "evidence/before"
        assert result["healthy"]["before_bytes"] == {
            path.relative_to(old).as_posix(): digest(path) for path in old.rglob("*.json")}
        result["gca_fault"]["previous_capture_unchanged"] = True
    ams = args.run / "ams"
    prepare(runtime, ams, artifact, probe, welcome=False)
    with started(ams, args.bootstrap) as console:
        result["ams_before"] = query(console, "before")
        assert not (ams / "evidence/before" / AMS / "welcomeMessage.json").exists()
        console.command("player fixturewelcome spawn", r"fixturewelcome joined the game")
        result["native_welcome_creation"] = query(console, "welcome")
        welcome_archive = ams / "evidence/welcome" / AMS / "welcomeMessage.json"
        assert read(welcome_archive) == read(ams / "world" / AMS / "welcomeMessage.json")
        result["ams_fault"] = refuse_native_failure(
            ams, console, AMS / "block_chunkloader.json", "blockChunkloader noteblock time 223",
            r"(?i)System chat: .*block_chunkloader\.json", True)
        console.send("blockChunkloader noteblock time 245")
        wait_until(lambda: read(ams / "world" / AMS / "block_chunkloader.json")["noteblock"]["time"] == 245)
        result["ams_fault"]["refuses_after_later_success"] = query(console, "later", result="refused")
    cold = args.run / "cold"
    prepare(runtime, cold, artifact, probe)
    shutil.copytree(hot / "evidence/before", cold / "world", dirs_exist_ok=True)
    with started(cold, args.bootstrap) as console:
        limit = time.monotonic() + 16
        while time.monotonic() < limit:
            listing = console.command("list", r"There are \d+ of")
            if "fixturebot" in listing:
                break
            time.sleep(.2)
        else:
            raise AssertionError("The native GCA resident did not cold-start")
        result["cold"] = query(console, "cold", "checkpoint")
        cold_files = cold / "evidence/cold"
        assert set(read(cold_files / GCA / "residents.json")) == {"fixturebot"}
        assert read(cold_files / AMS / "block_chunkloader.json")["noteblock"]["time"] == 300
        result["cold_native_resident_and_ams_config"] = True
    data = json.dumps(result, indent=2, ensure_ascii=False) + "\n"
    (args.run / "result.json").write_text(data, encoding="utf-8")
    print(data)


if __name__ == "__main__":
    main()
