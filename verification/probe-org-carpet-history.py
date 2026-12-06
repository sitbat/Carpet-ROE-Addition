"""Reboot a real loopback server to verify the fixed ORG migration history lane."""

import argparse
from datetime import datetime, timedelta
import importlib.util
import json
from pathlib import Path
import re
import time


spec = importlib.util.spec_from_file_location("mod_files", Path(__file__).with_name("probe-native-mod-files.py"))
native = importlib.util.module_from_spec(spec)
spec.loader.exec_module(native)

RULES = Path("config/carpet-org-addition/rules.json")
MARKER = Path("data/roe-online-backup-checkpoint.dat")
FAKE_CLOCK = 1760000000000
PLAYER_BACKUPS = Path("config/carpet-org-addition/backups/playerdata")
PLAYER_FILE = "334fb61e-1301-4737-a892-d786add15932.dat"


def preset(label, value):
    return (f"checkpointRestart true\nfakePlayerResident true\nallowSpawningOfflinePlayers true\n"
            f"commandSpectator {value}\n# {label}\n").encode("utf-8")


def launch(args, server, launcher, log, agent=None, agent_mode=None):
    command = [args.java, "-XX:ActiveProcessorCount=6", "-Xms512M", "-Xmx2G", "-Dfile.encoding=UTF-8",
               "-Dhttp.proxyHost=127.0.0.1", "-Dhttp.proxyPort=1", "-Dhttps.proxyHost=127.0.0.1",
               "-Dhttps.proxyPort=1", "-Dcarpet.roe.onlineCheckpoint.fixedC2me=true"]
    if agent:
        setting = f"={agent_mode}" if agent_mode else ""
        command.append(f"-javaagent:{agent.resolve()}{setting}")
    return native.terrain.Console(server, [*command, "-jar", launcher, "nogui"], log)


def wait_ready(console):
    console.expect(r"Captured the fixed C2ME startup baseline", timeout=95)
    console.expect(r"Done \([0-9.]+s\)!", timeout=95)


def history(world):
    return {p.name: native.digest(p) for p in world.glob("backup_*_carpet.conf")}


def known_rules(world, value):
    return json.loads((world / RULES).read_text(encoding="utf-8"))["rules"]["commandSpectator"] == value


def capture(console, server, sequence, checkpoint):
    for attempt in range(6):
        label = f"{sequence:02x}{attempt:02x}" * 8
        receipt = native.reply(console, label, checkpoint)
        if receipt["status"] == "ready":
            stage = native.owned_stage(server, label, receipt)
            assert (stage / MARKER).is_file() == checkpoint
            return receipt, stage
        assert ("being prepared" in receipt["reason"] or "unflushed roster changes" in receipt["reason"]), receipt
        time.sleep(.20)
    raise AssertionError(receipt)


def exercise_healthy(args, server, launcher):
    world = server / "world"
    assert not history(world), "Provide a fixture with no existing ORG history"
    assert not (world / RULES).exists(), "Provide an unmigrated ORG fixture"
    base = preset("first native migration", "true")
    other = preset("second native migration", "false")
    (world / "carpet.conf").write_bytes(base)
    archived = {}
    evidence = {}
    processes = set()
    for index, label in enumerate(("seed", "cold-1", "cold-2", "cold-remigrate"), start=1):
        before = history(world)
        if label == "cold-remigrate":
            # Offline mutation only in this synthetic fixture to re-enable the native migration.
            (world / RULES).replace(args.run / "fixture-rules-before-remigration.json")
            (world / "carpet.conf").write_bytes(other)
        console = launch(args, server, launcher, args.run / f"{label}.log")
        try:
            assert console.process.pid not in processes
            processes.add(console.process.pid)
            wait_ready(console)
            after = history(world)
            if label in ("seed", "cold-remigrate"):
                created, = after.keys() - before.keys()
                assert (world / created).read_bytes() == (base if label == "seed" else other)
            else:
                assert after == before
            assert all(after[n] == digest for n, digest in before.items())
            assert "commandSpectator " not in (world / "carpet.conf").read_text(encoding="utf-8")
            value = "true" if label in ("seed", "cold-1") else "false"
            assert known_rules(world, value)
            if label == "cold-1":
                console.command("carpet setDefault commandSpectator false", r"commandSpectator")
                value = "false"
                assert known_rules(world, value)
            first_clock = native.gametime(console)
            captures = {}
            for offset, name in enumerate(("ordinary", "checkpoint")):
                receipt, stage = capture(console, server, index * 4 + offset, offset == 1)
                assert history(stage) == after and known_rules(stage, value)
                captures[name] = receipt
                archived[stage] = after.copy()
            assert native.gametime(console) > first_clock
            assert history(world) == after
            assert all(history(stage) == hashes for stage, hashes in archived.items())
            evidence[label] = {"before": before, "after": after, "activeRule": value, "captures": captures}
        finally:
            console.stop()
        assert console.process.returncode == 0
    return {"boots": evidence, "separateJvmCount": len(processes)}


def exercise_player_backups(args, server, launcher):
    world = server / "world"
    (world / "carpet.conf").write_bytes(preset("native player history", "true") + b"checkpointBackup true\n")
    recent = (datetime.now() - timedelta(days=1)).strftime("%Y-%m-%d_%H-%M-%S") + "_4671"
    expired = "2000-01-02_03-04-05_4671"
    kept = PLAYER_BACKUPS / recent / PLAYER_FILE
    removed = PLAYER_BACKUPS / expired / PLAYER_FILE
    kept_bytes = b"historical player data retained byte-for-byte\x00\xff"
    expired_bytes = b"historical player data removed by native expiry"
    for relative, payload in ((kept, kept_bytes), (removed, expired_bytes)):
        target = world / relative
        target.parent.mkdir(parents=True)
        target.write_bytes(payload)
    if args.case == "player-backup-bad-name":
        invalid = world / PLAYER_BACKUPS / "2096-02-30_03-04-05_4671" / PLAYER_FILE
        invalid.parent.mkdir(parents=True)
        invalid.write_bytes(b"bad calendar date")
    console = launch(args, server, launcher, args.run / f"{args.case}.log")
    try:
        wait_ready(console)
        assert not (world / removed.parent).exists()
        assert (world / kept).read_bytes() == kept_bytes
        if args.case == "player-backup-bad-name":
            receipt = native.reply(console, "ab" * 16)
            assert receipt["status"] == "rejected" and "without reviewed owners" in receipt["reason"], receipt
            assert invalid.is_file()
            return {"receipt": receipt}
        results = {}
        for sequence, checkpoint in ((1, False), (2, True)):
            receipt, stage = capture(console, server, sequence, checkpoint)
            assert (stage / kept).read_bytes() == kept_bytes
            assert not (stage / removed).exists()
            results[receipt["mode"]] = receipt
        return {"kept": kept.as_posix(), "expired": removed.as_posix(), "captures": results}
    finally:
        console.stop()


def exercise_rejection(args, server, launcher):
    world = server / "world"
    assert not (world / RULES).exists()
    source = world / "carpet.conf"
    source.write_bytes(preset("fault control", "true"))
    fixture = world / f"backup_{FAKE_CLOCK}_carpet.conf"
    if args.case == "collision":
        assert args.clock_agent is not None
        protected = b"# Original history remains intact\n"
        fixture.write_bytes(protected)
        console = launch(args, server, launcher, args.run / "collision.log", args.clock_agent)
        try:
            console.expect(r"IllegalStateException: The backup file already exists", timeout=95)
        finally:
            console.stop()
        assert fixture.read_bytes() == protected
        assert not (server / "roe-backup-stage").exists()
        return {"nativeCollision": True, "oldBytesPreserved": True, "readyStage": False}

    if args.case == "copy-close":
        assert args.clock_agent is not None
        original = source.read_bytes()
        console = launch(args, server, launcher, args.run / "copy-close.log", args.clock_agent, "copy-close")
        try:
            console.expect(r"Unable to copy file", timeout=95)
            console.expect(r"fixture copy close failure after flush", timeout=95)
            wait_ready(console)
            before = native.gametime(console)
            rejected = native.reply(console, "ac" * 16)
            after = native.gametime(console)
            assert rejected["status"] == "rejected" and "migration backup did not complete" in rejected["reason"], rejected
            assert fixture.read_bytes() == original and after > before
            assert not (server / "roe-backup-stage" / rejected["id"]).exists()
        finally:
            console.stop()
        return {"receipt": rejected, "copiedBytesMatchSource": True, "tickBefore": before, "tickAfter": after}

    rules = world / RULES
    rules.parent.mkdir(parents=True, exist_ok=True)
    rules.write_text('{"data_version":4,"rules":{}}\n', encoding="utf-8")
    if args.case == "bad-name":
        fixture = world / f"backup_0{FAKE_CLOCK}_carpet.conf"
        fixture.write_bytes(b"# Counterfeit name\n")
        expected = "Invalid ORG Carpet backup name"
    elif args.case == "bad-utf8":
        fixture.write_bytes(b"\xff\xfe\x00")
        expected = "Invalid UTF-8 in the sealed ORG Carpet backup"
    else:
        fixture.mkdir()
        expected = "ORG Carpet backup path is a directory"
    console = launch(args, server, launcher, args.run / f"{args.case}.log")
    try:
        wait_ready(console)
        before = native.gametime(console)
        rejected = native.reply(console, "ac" * 16)
        after = native.gametime(console)
        assert rejected["status"] == "rejected" and expected in rejected["reason"], rejected
        assert not (server / "roe-backup-stage" / rejected["id"]).exists() and after > before
    finally:
        console.stop()
    return {"receipt": rejected, "tickBefore": before, "tickAfter": after}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runtime", type=Path)
    parser.add_argument("jars", type=Path)
    parser.add_argument("run", type=Path)
    parser.add_argument("--world", type=Path)
    parser.add_argument("--mod", type=Path, action="append", default=[])
    parser.add_argument("--java", default="java")
    parser.add_argument("--case", choices=("healthy", "bad-name", "bad-utf8", "directory", "collision", "copy-close",
                                           "player-backups", "player-backup-bad-name"),
                        default="healthy")
    parser.add_argument("--clock-agent", type=Path)
    args = parser.parse_args()
    args.core_only = False
    server, launcher = native.prepare(args)
    result = {"jars": {p.name: native.digest(p) for p in (server / "mods").glob("*.jar")}}
    if args.case == "healthy":
        result.update(exercise_healthy(args, server, launcher))
    elif args.case in {"player-backups", "player-backup-bad-name"}:
        result.update(exercise_player_backups(args, server, launcher))
    else:
        result.update(exercise_rejection(args, server, launcher))
    if args.clock_agent:
        result["clockAgentSha256"] = native.digest(args.clock_agent)
    (args.run / "evidence.json").write_text(json.dumps(result, indent=2), encoding="utf-8")


if __name__ == "__main__":
    main()
