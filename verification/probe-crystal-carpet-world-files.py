"""Check the fixed Crystal Carpet Addition native config on a private loopback world."""

import argparse
import importlib.util
import json
from pathlib import Path
import shutil
import stat
import time
import uuid
from zipfile import ZipFile


SPEC = importlib.util.spec_from_file_location(
    "native_files", Path(__file__).with_name("probe-native-mod-files.py"))
NATIVE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(NATIVE)
CCA_SHA = "571a2fdb0bb6e257d043a46b6af4ce529e3135fef44a91252bcab3f673d466ce"
RULE = "NoBatSpawn"
TRANSIENT = ("still advancing", "is advancing", "holders are transitioning", "chunk state changed",
             "does not have stable", "capture changed", "might have changed", "scheduler is busy",
             "exceeded its time", "ownership changed", "in transition")


def prepare(runtime, build, cca, run, mode):
    fixture = run.with_name(run.name + "-fixture-world")
    shutil.copytree(runtime / "world", fixture, ignore=shutil.ignore_patterns(
        "session.lock", "serverconfig", "scripts", "carpet.conf", "cca.conf"))
    (fixture / "carpet.conf").write_text("scriptsAutoload false\n", encoding="utf-8")
    if mode == "startup-rule":
        (fixture / "cca.conf").write_text("RemoveHighSpeedPearls true\n", encoding="utf-8")
    server, launcher = NATIVE.terrain.prepare(runtime, run, build, fixture)
    mods = server / "mods"
    for jar in mods.glob("*.jar"):
        if not jar.name.startswith(("c2me-fabric-", "fabric-api-", "fabric-carpet-")) and (
                jar.name != "carpet-roe-fixed-storage.jar"):
            jar.unlink()
    lux, = (runtime / "mods").glob("ScalableLux-*.jar")
    shutil.copy2(lux, mods)
    installed = mods / cca.name
    shutil.copy2(cca, installed)
    if mode == "change-jar":
        with ZipFile(installed, "a") as jar:
            jar.comment = b"different artifact in isolated acceptance test"
        assert NATIVE.digest(installed) != CCA_SHA
    return server, launcher, NATIVE.digest(installed)


def snapshot(console, server, rejected_reason=None):
    for _ in range(8):
        request = uuid.uuid4().hex
        receipt = NATIVE.reply(console, request)
        stage = server / "roe-backup-stage" / request
        if rejected_reason is not None:
            assert receipt["status"] == "rejected" and rejected_reason in receipt["reason"], receipt
            assert not stage.exists()
            return receipt, None
        if receipt["status"] == "ready":
            manifest = stage / "roe-capture-manifest.json"
            assert NATIVE.digest(manifest) == receipt["manifest_sha256"], receipt
            return receipt, stage / "world"
        assert any(reason in receipt["reason"].lower() for reason in TRANSIENT), receipt
        time.sleep(.5)
    raise AssertionError(receipt)


def set_default(console, live, default):
    console.command(f"cca setDefault {RULE} {default}", rf"{RULE}.*{default}")
    until = time.monotonic() + 5
    while time.monotonic() < until:
        if live.is_file() and f"{RULE} {default}" in live.read_text(encoding="utf-8"):
            return
        time.sleep(.025)
    raise AssertionError(f"Native cca.conf did not persist {RULE} {default}")


def exercise(console, server):
    live = server / "world/cca.conf"
    absent, first_world = snapshot(console, server)
    assert not live.exists() and not (first_world / live.name).exists()

    set_default(console, live, "true")
    created, created_world = snapshot(console, server)
    staged = created_world / live.name
    expected_created = live.read_bytes()
    assert staged.read_bytes() == expected_created

    set_default(console, live, "false")
    updated, updated_world = snapshot(console, server)
    expected_updated = live.read_bytes()
    assert (updated_world / live.name).read_bytes() == expected_updated != expected_created
    assert staged.read_bytes() == expected_created

    console.command(f"cca removeDefault {RULE}", rf"{RULE}")
    removed, removed_world = snapshot(console, server)
    assert live.is_file() and RULE not in live.read_text(encoding="utf-8")
    assert (removed_world / live.name).read_bytes() == live.read_bytes()

    before = NATIVE.gametime(console)
    mode = live.stat().st_mode
    live.chmod(stat.S_IREAD)
    try:
        console.command(f"cca setDefault {RULE} true", r"AccessDeniedException.*cca\.conf")
        fault, _ = snapshot(console, server, "a native Carpet config write failed")
        assert live.read_bytes() == (removed_world / live.name).read_bytes()
    finally:
        live.chmod(mode)
    after = NATIVE.gametime(console)
    assert after > before, (before, after)
    assert staged.read_bytes() == expected_created
    assert (updated_world / live.name).read_bytes() == expected_updated
    for receipt, world in ((absent, first_world), (created, created_world),
                           (updated, updated_world), (removed, removed_world)):
        assert NATIVE.digest(world.parent / "roe-capture-manifest.json") == receipt["manifest_sha256"]
    return {"startup_absence": absent, "created": created, "updated": updated, "removed_rule": removed,
            "native_write_fault": fault, "running_game_time": [before, after], "older_stages_preserved": True}


def run_case(runtime, build, cca, run, java, mode):
    server, launcher, installed = prepare(runtime, build, cca, run, mode)
    console = NATIVE.terrain.Console(server, [
        java, "-XX:ActiveProcessorCount=4", "-Xms512m", "-Xmx2048m",
        "-Dcarpet.roe.onlineCheckpoint.fixedC2me=true", "-Dcarpet.roe.onlineCheckpoint=true",
        "-Dcarpet.roe.checkpoint.fixedC2meTerrain=true", "-Dcarpet.roe.checkpoint.fixedC2meAux=true",
        "-jar", launcher, "nogui"], run / "console.log")
    try:
        console.expect(r"Captured the fixed C2ME startup baseline", timeout=90)
        console.expect(r"Done ", timeout=90)
        if mode == "change-jar":
            live = server / "world/cca.conf"
            set_default(console, live, "true")
            refusal, _ = snapshot(console, server, "The installed Crystal Carpet Addition artifact")
            result = {"unsupported_artifact": refusal}
        elif mode == "toggle-rule":
            console.command("cca ItemShadowing true", r"ItemShadowing.*true")
            console.command("cca ItemShadowing false", r"ItemShadowing.*false")
            refusal, _ = snapshot(console, server, "was enabled: ItemShadowing")
            result = {"sticky_enabled_rule": refusal}
        elif mode == "startup-rule":
            refusal, _ = snapshot(console, server, "was enabled: RemoveHighSpeedPearls")
            result = {"startup_enabled_rule": refusal}
        else:
            result = exercise(console, server)
    finally:
        console.stop()
    result["artifact_sha256"] = {"crystal_carpet_addition": installed,
                                  "carpet_roe": NATIVE.digest(build / "carpet-roe-fixed-storage.jar")}
    (run / "evidence.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runtime", type=Path)
    parser.add_argument("build", type=Path)
    parser.add_argument("cca", type=Path)
    parser.add_argument("run", type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--mode", choices=("healthy", "change-jar", "toggle-rule", "startup-rule"), default="healthy")
    options = parser.parse_args()
    assert NATIVE.digest(options.cca) == CCA_SHA
    run_case(options.runtime.resolve(), options.build.resolve(), options.cca.resolve(), options.run.resolve(),
             options.java, options.mode)
