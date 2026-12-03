"""Run the actual snapshotNormal Java command and test fixed TIS file ownership on loopback."""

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
import uuid


spec = importlib.util.spec_from_file_location("terrain", Path(__file__).with_name("probe-fixed-terrain.py"))
terrain = importlib.util.module_from_spec(spec)
spec.loader.exec_module(terrain)

LOGGER = Path("config/carpettisaddition/logger_subscriptions.json")
FABRIC_REGISTRY = Path("world/data/fabric/registry_entries.dat")
ID_ADD, ID_REMOVE, ID_FAULT = "17" * 16, "28" * 16, "39" * 16
ID_RECORDER_OUTSIDE, ID_RECORDER_INSIDE = "4a" * 16, "5b" * 16
ID_CHECKPOINT = "6c" * 16
ID_MARKER = "7d" * 16
ID_ROSTER_DIRTY = "8e" * 16


def gametime(console):
    pattern = r"The game time is ([0-9]+) tick"
    return int(re.search(pattern, console.command("time query gametime", pattern))[1])


def reply(console, id, checkpoint=False):
    prefix = r"CARPET_ROE_BACKUP_CAPTURE_V2 "
    command = "snapshot" if checkpoint else "snapshotNormal"
    line = console.command(f"carpetroecheckpoint {command} {id} 500", prefix + rf".*{id}")
    return json.loads(line.split("CARPET_ROE_BACKUP_CAPTURE_V2 ", 1)[1])


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def wait_logger(path, player):
    deadline = time.monotonic() + 12
    while time.monotonic() < deadline:
        try:
            if player(json.loads(path.read_text(encoding="utf-8"))):
                return
        except (FileNotFoundError, json.JSONDecodeError, PermissionError):
            pass
        time.sleep(.04)
    raise AssertionError(f"Native logger result did not converge at {path.name}")


def tps_in_subscriptions(data):
    if isinstance(data, dict):
        return "tps" in data or any(tps_in_subscriptions(value) for value in data.values())
    if isinstance(data, list):
        return any(tps_in_subscriptions(value) for value in data)
    return False


def owned_stage(server, id, receipt):
    assert receipt["status"] == "ready", receipt
    root = server / "roe-backup-stage" / id
    stage = root / "world"
    assert stage.is_dir() and not (stage / LOGGER).exists()
    manifest = root / "roe-capture-manifest.json"
    assert digest(manifest) == receipt["manifest_sha256"]
    index = json.loads(manifest.read_text(encoding="utf-8"))
    assert all(index[key] == receipt[key] for key in ("id", "world_name", "mode", "tick"))
    paths = {p.relative_to(root).as_posix() for p in stage.rglob("*") if p.is_file()}
    assert paths == {entry["path"] for entry in index["files"]}
    assert sum(e["size"] for e in index["files"]) == receipt["bytes"]
    for entry in index["files"]:
        path = root / entry["path"]
        assert path.stat().st_size == entry["size"] and digest(path) == entry["sha256"]
    level = terrain.read_nbt(gzip.decompress((stage / "level.dat").read_bytes()))["Data"]
    assert level["Time"] == receipt["tick"]
    return stage


def exercise(console, server, recorder, checkpoint, crystal, inventory):
    logger = server / LOGGER
    console.command("carpet setDefault persistentLoggerSubscription true", r"persistentLoggerSubscription")
    if crystal:
        console.command("cca setDefault NoBatSpawn true", r"NoBatSpawn")
    console.command("player Roefile spawn at 2 -60 4", r"Roefile.*joined the game")
    console.send("execute as Roefile run log tps")
    wait_logger(logger, tps_in_subscriptions)
    roster_first = None
    if inventory:
        roster_first = reply(console, ID_ROSTER_DIRTY)
        if roster_first["status"] == "rejected":
            assert "unflushed roster changes" in roster_first["reason"], roster_first
            assert not (server / "roe-backup-stage" / ID_ROSTER_DIRTY).exists()
        else:
            owned_stage(server, ID_ROSTER_DIRTY, roster_first)
        raw_uuid = r"\[I;\s*(-?\d+),\s*(-?\d+),\s*(-?\d+),\s*(-?\d+)\s*\]"
        uuid_row = re.search(raw_uuid, console.command("data get entity Roefile UUID", raw_uuid))
        player_id = uuid.UUID(bytes=struct.pack(">4i", *map(int, uuid_row.groups())))
        console.command(f"inventorysync trust {player_id} Roefile", r"Trusted fake-player account Roefile")
    time.sleep(.8)
    before_add = gametime(console)
    added = reply(console, ID_ADD)
    first_stage = owned_stage(server, ID_ADD, added)
    if inventory:
        roster = Path("command-gui-inventory-sync/known-bots.json")
        stage_roster = (first_stage / roster).read_bytes()
        assert stage_roster == (server / "world" / roster).read_bytes()
        assert json.loads(stage_roster)["bots"][str(player_id)] == "Roefile"
    first_file = first_stage / "carpet.conf"
    first_sha = digest(first_file)
    assert re.search(r"(?m)^persistentLoggerSubscription true$", first_file.read_text(encoding="utf-8"))
    if crystal:
        assert re.search(r"(?m)^NoBatSpawn true$", (first_stage / "cca.conf").read_text(encoding="utf-8"))
    assert gametime(console) > before_add

    console.send("execute as Roefile run log clear")
    wait_logger(logger, lambda item: not tps_in_subscriptions(item))
    console.command("carpet removeDefault persistentLoggerSubscription", r"persistentLoggerSubscription")
    if crystal:
        console.command("cca removeDefault NoBatSpawn", r"NoBatSpawn")
    removed = reply(console, ID_REMOVE)
    second_stage = owned_stage(server, ID_REMOVE, removed)
    assert "persistentLoggerSubscription" not in (second_stage / "carpet.conf").read_text(encoding="utf-8")
    if crystal:
        new = second_stage / "cca.conf"
        assert not new.exists() or "NoBatSpawn" not in new.read_text(encoding="utf-8")
        assert re.search(r"(?m)^NoBatSpawn true$", (first_stage / "cca.conf").read_text(encoding="utf-8"))
    assert digest(first_file) == first_sha
    checkpoint_evidence = None
    if checkpoint:
        console.command("carpet setDefault checkpointRestart true", r"checkpointRestart")
        checkpoint_evidence = reply(console, ID_CHECKPOINT, checkpoint=True)
        saved = owned_stage(server, ID_CHECKPOINT, checkpoint_evidence)
        assert checkpoint_evidence["mode"] == "checkpoint" and checkpoint_evidence["batch"]
        assert (saved / "data" / "roe-online-backup-checkpoint.dat").is_file()
        residents = saved / "serverconfig/guglecarpetaddition/residents.json"
        assert "Roefile" in json.loads(residents.read_text(encoding="utf-8")), residents.name

    migration_witness = {}
    for backup in first_stage.glob("backup_*_carpet.conf"):
        original = server / "world" / backup.name
        assert digest(original) == digest(backup) == digest(second_stage / backup.name)
        migration_witness["observedOrgMigrationSha256"] = digest(backup)

    if recorder:
        setup_recorder(console, server, recorder)
        marker = ID_RECORDER_OUTSIDE if recorder == "outside" else ID_RECORDER_INSIDE
        requested = reply(console, marker)
        if recorder == "outside":
            staged = owned_stage(server, marker, requested)
            assert not list(staged.rglob("rec_*.jsonl"))
        else:
            assert requested["status"] == "rejected" and "TIS lifetime recorder" in requested["reason"], requested
            assert not (server / "roe-backup-stage" / marker).exists()
        return {"added": added, "removed": removed, "configuredRecorder": recorder, "recorderReceipt": requested,
                **migration_witness}

    active_marker = server / "world/data/roe-restart-checkpoint.dat"
    with active_marker.open("xb") as handle:
        handle.write(b"isolated startup marker path occupation\n")
    try:
        marker_refusal = reply(console, ID_MARKER)
        assert marker_refusal["status"] == "rejected" and "startup checkpoint path" in marker_refusal["reason"]
        assert not (server / "roe-backup-stage" / ID_MARKER).exists()
    finally:
        active_marker.unlink()
    console.command("carpet setDefault persistentLoggerSubscription true", r"persistentLoggerSubscription")
    wait_logger(logger, lambda item: not tps_in_subscriptions(item))
    invalid = logger.with_suffix(".fixture-saved")
    logger.replace(invalid)
    logger.mkdir()
    before_fault = gametime(console)
    console.send("execute as Roefile run log tps")
    console.expect(r"Failed to write logger subscription storage file")
    rejected = reply(console, ID_FAULT)
    after_fault = gametime(console)
    assert rejected["status"] == "rejected" and "TIS native logger write" in rejected["reason"], rejected
    assert after_fault > before_fault
    assert not (server / "roe-backup-stage" / ID_FAULT).exists()
    assert digest(first_file) == first_sha
    return {"added": added, "removed": removed, "rejected": rejected, "clockBeforeFault": before_fault,
            "clockAfterFault": after_fault, "oldCarpetConfSha256": first_sha, "externalLoggerArchived": False,
            "checkpoint": checkpoint_evidence, "markerRefusal": marker_refusal,
            "firstRosterReceipt": roster_first, **migration_witness}


def setup_recorder(console, server, location):
    config = server / "config/carpettisaddition/lifetime/recorder_config.json"
    current = json.loads(config.read_text(encoding="utf-8"))
    current["enabled"] = True
    current["outputDirectory"] = "world/fixture-lifetime" if location == "inside" else "config/carpettisaddition/lifetime/records"
    config.write_text(json.dumps(current, indent=2), encoding="utf-8")
    console.command("lifetime recorder reload", r"(?i)(reload.*config|config.*reload)")
    console.command("lifetime tracking start", r"(?i)lifetime track(?:er|ing) started")
    directory = server / current["outputDirectory"]
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline and not list(directory.glob("rec_*.jsonl")):
        time.sleep(.04)
    assert list(directory.glob("rec_*.jsonl"))


def prepare(options):
    server, launcher = terrain.prepare(options.runtime, options.run, options.jars, options.world)
    lux, = (options.runtime / "mods").glob("ScalableLux-*.jar")
    shutil.copy2(lux, server / "mods")
    # The production admission check should see the production launcher stack.
    (server / "mods/carpet-roe-fixed-storage-verification.jar").unlink(missing_ok=True)
    for mod in options.mod:
        shutil.copy2(mod, server / "mods")
    if options.core_only:
        # The synthetic input is reused across test stacks. This profile has no GCA or AMS installation.
        stale = server / "world/serverconfig/guglecarpetaddition"
        if stale.is_dir():
            for path in stale.glob("*.json"):
                path.unlink()
        for jar in (server / "mods").glob("carpet-ams-addition-*.jar"):
            jar.unlink()
    return server, launcher


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runtime", type=Path)
    parser.add_argument("jars", type=Path)
    parser.add_argument("run", type=Path)
    parser.add_argument("--world", type=Path)
    parser.add_argument("--mod", type=Path, action="append", default=[])
    parser.add_argument("--java", default="java")
    parser.add_argument("--recorder", choices=("inside", "outside"))
    parser.add_argument("--core-only", action="store_true")
    parser.add_argument("--boot-only", action="store_true")
    parser.add_argument("--expect-refusal")
    parser.add_argument("--checkpoint", action="store_true")
    parser.add_argument("--crystal", action="store_true")
    parser.add_argument("--inventory", action="store_true")
    parser.add_argument("--fault-fabric-registry", type=Path)
    args = parser.parse_args()
    server, launcher = prepare(args)
    if args.fault_fabric_registry:
        registry = server / FABRIC_REGISTRY
        registry.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(args.fault_fabric_registry, registry)
        registry.with_name(registry.name + "_tmp").mkdir()
    launch = [args.java, "-XX:ActiveProcessorCount=6", "-Xms512M", "-Xmx2G", "-Dfile.encoding=UTF-8",
              "-Dhttp.proxyHost=127.0.0.1", "-Dhttp.proxyPort=1", "-Dhttps.proxyHost=127.0.0.1",
              "-Dhttps.proxyPort=1", "-Dcarpet.roe.onlineCheckpoint.fixedC2me=true", "-jar", launcher, "nogui"]
    console = terrain.Console(server, launch, args.run / "console.log")
    try:
        if args.fault_fabric_registry:
            console.expect(r"Failed to write the registry entries file!", timeout=95)
        console.expect(r"Captured the fixed C2ME startup baseline", timeout=95)
        console.expect(r"Done \([0-9.]+s\)!", timeout=95)
        result = {"jars": {jar.name: digest(jar) for jar in (server / "mods").glob("*.jar")}}
        if args.fault_fabric_registry:
            result["originalRegistryBytesPreserved"] = (
                digest(args.fault_fabric_registry) == digest(server / FABRIC_REGISTRY))
            assert result["originalRegistryBytesPreserved"]
        if args.expect_refusal:
            before = gametime(console)
            receipt = reply(console, ID_FAULT)
            after = gametime(console)
            assert receipt["status"] == "rejected" and args.expect_refusal in receipt["reason"], receipt
            assert not (server / "roe-backup-stage" / ID_FAULT).exists()
            assert after > before
            result["refused"] = receipt
            result["clockBeforeRefusal"] = before
            result["clockAfterRefusal"] = after
        elif not args.boot_only:
            result.update(exercise(console, server, args.recorder, args.checkpoint, args.crystal, args.inventory))
            result["crystalDefaultAddRemoveChecked"] = args.crystal
        (args.run / "evidence.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
    finally:
        console.stop()


if __name__ == "__main__":
    main()
