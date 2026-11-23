"""Run a disposable, loopback-only Minecraft 26.3 Fabric test server."""

import argparse
import json
from pathlib import Path
import queue
import shutil
import subprocess
import sys
import threading
import time


INSTALLER = "fabric-server-mc.26.3-loader.0.20.1-launcher.1.1.2.jar"
SERVER_CACHE = ".fabric/server"
MARKER = ".carpet-roe-verification"
FLAT_SETTINGS = json.dumps(
    {
        "biome": "minecraft:plains",
        "layers": [
            {"block": "minecraft:bedrock", "height": 1},
            {"block": "minecraft:dirt", "height": 2},
            {"block": "minecraft:grass_block", "height": 1},
        ],
    },
    separators=(",", ":"),
)
SERVER_PROPERTIES = {
    "server-ip": "127.0.0.1",
    "server-port": "0",
    "online-mode": "false",
    "enable-rcon": "false",
    "enable-query": "false",
    "enable-status": "false",
    "pause-when-empty-seconds": "0",
    "view-distance": "2",
    "simulation-distance": "2",
    "level-name": "world",
    "level-type": "minecraft:flat",
    "generate-structures": "false",
    "generator-settings": FLAT_SETTINGS,
    "level-seed": "891445",
}


def prepare_directory(args):
    run_dir = args.run_dir.resolve()
    if args.restart:
        if not (run_dir / MARKER).is_file():
            raise ValueError("--restart requires a directory created by this script")
        if args.mod or args.rule:
            raise ValueError("--restart reuses the existing mods and rule configuration")
    else:
        if args.prepared_server is None or not args.accept_eula:
            raise ValueError("new runs need --prepared-server and --accept-eula")

        server = args.prepared_server.resolve()
        binaries = [
            "server.jar",
            INSTALLER,
            f"{SERVER_CACHE}/26.3-server.jar",
            f"{SERVER_CACHE}/fabric-loader-server-0.20.1-minecraft-26.3.jar",
        ]
        for name in binaries:
            if not (server / name).is_file():
                raise FileNotFoundError(server / name)
        if not (server / "libraries").is_dir():
            raise FileNotFoundError(server / "libraries")
        if len({path.name for path in args.mod}) != len(args.mod):
            raise ValueError("mod JAR filenames must be unique")
        for mod in args.mod:
            if not mod.is_file() or mod.suffix != ".jar":
                raise ValueError(f"invalid mod JAR: {mod}")

        run_dir.mkdir(parents=True, exist_ok=False)
        for name in binaries:
            target = run_dir / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(server / name, target)
        shutil.copytree(server / "libraries", run_dir / "libraries")
        (run_dir / "mods").mkdir()
        for mod in args.mod:
            shutil.copyfile(mod, run_dir / "mods" / mod.name)
        (run_dir / "eula.txt").write_text("eula=true\n", encoding="ascii")

        if args.initial_world is not None:
            shutil.copytree(args.initial_world.resolve(), run_dir / "world")
        if args.rule:
            filename, name, value = args.rule
            if Path(filename).name != filename or not filename.endswith(".conf"):
                raise ValueError("the rule config must be a single .conf filename")
            (run_dir / "world").mkdir(exist_ok=True)
            config = run_dir / "world" / filename
            lines = config.read_text(encoding="utf-8").splitlines() if config.exists() else []
            lines = [line for line in lines if line.split(maxsplit=1)[:1] != [name]]
            lines.append(f"{name} {value}")
            config.write_text("\n".join(lines) + "\n", encoding="utf-8")
        (run_dir / MARKER).touch()

    # Reapply the fixed loopback binding on restart. The server rewrites this file.
    properties = "".join(f"{key}={value}\n" for key, value in SERVER_PROPERTIES.items())
    (run_dir / "server.properties").write_text(properties, encoding="ascii")
    return run_dir


def read_console(stdout, log_path, lines):
    with log_path.open("w", encoding="utf-8") as log:
        for line in stdout:
            log.write(line)
            log.flush()
            lines.put(line)
    lines.put(None)


def wait_for_lines(lines, wanted, timeout):
    deadline = time.monotonic() + timeout
    while wanted:
        wait = deadline - time.monotonic()
        if wait <= 0:
            raise TimeoutError(f"server did not print: {wanted}")
        try:
            line = lines.get(timeout=wait)
        except queue.Empty as exc:
            raise TimeoutError(f"server did not print: {wanted}") from exc
        if line is None:
            raise RuntimeError(f"server exited before printing: {wanted}")
        if "Encountered an unexpected exception" in line or "This crash report has been saved" in line:
            raise RuntimeError(line.strip())
        for needle in wanted[:]:
            if needle in line:
                print(line.rstrip(), flush=True)
                wanted.remove(needle)


def send_command(process, command):
    process.stdin.write(command + "\n")
    process.stdin.flush()


def run_server(args):
    run_dir = prepare_directory(args)
    log_name = "console-restart.log" if args.restart else "console.log"
    java = shutil.which(args.java)
    if java is None:
        raise FileNotFoundError(args.java)
    options = [
        "-XX:ActiveProcessorCount=8",
        "-Xms768m",
        "-Xmx2048m",
        "-Dfile.encoding=UTF-8",
        "-Dterminal.jline=false",
        "-Dterminal.ansi=false",
        "-Dmixin.debug.export=true",
        "-Dmixin.debug.export.filter=net.minecraft.world.level.Level",
        "-Xlog:gc*:file=gc.log:time,uptime,level,tags",
    ]
    if args.jfr:
        options.extend([
            "-XX:+UnlockDiagnosticVMOptions",
            "-XX:+DebugNonSafepoints",
            "-XX:StartFlightRecording=filename=profile.jfr,settings=profile,dumponexit=true,maxsize=128m",
        ])
    command = [java, *options, *args.java_arg, "-jar", INSTALLER, "nogui"]
    with subprocess.Popen(
        command,
        cwd=run_dir,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
    ) as process:
        lines = queue.Queue()
        console = threading.Thread(target=read_console, args=(process.stdout, run_dir / log_name, lines))
        console.start()
        try:
            wait_for_lines(lines, ['For help, type "help"'], args.timeout)
            for console_command, expected in args.after_start:
                send_command(process, console_command)
                if expected != "-":
                    wait_for_lines(lines, [expected], args.timeout)
            wait_for_lines(lines, args.wait_for[:], args.timeout)
        finally:
            if process.poll() is None:
                try:
                    send_command(process, "stop")
                    process.wait(timeout=30)
                except (BrokenPipeError, subprocess.TimeoutExpired):
                    process.kill()
                    process.wait(timeout=10)
            console.join(timeout=5)
        if process.returncode != 0:
            raise RuntimeError(f"server returned {process.returncode}")
    print(f"Verification output in {run_dir}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run-dir", type=Path, required=True)
    parser.add_argument("--prepared-server", type=Path, help="existing Fabric 26.3 server with offline dependencies")
    parser.add_argument("--accept-eula", action="store_true")
    parser.add_argument("--mod", type=Path, action="append", default=[])
    parser.add_argument("--initial-world", type=Path, help="copy an offline world fixture into this run")
    parser.add_argument("--rule", nargs=3, metavar=("CONF", "RULE", "VALUE"))
    parser.add_argument("--restart", action="store_true")
    parser.add_argument("--java", default="java")
    parser.add_argument("--java-arg", action="append", default=[])
    parser.add_argument("--after-start", nargs=2, metavar=("COMMAND", "EXPECT"), action="append", default=[])
    parser.add_argument("--wait-for", action="append", default=[])
    parser.add_argument("--timeout", type=float, default=180)
    parser.add_argument("--jfr", action="store_true")
    args = parser.parse_args()
    try:
        run_server(args)
    except (OSError, RuntimeError, ValueError) as exc:
        print(f"{exc}; check {args.run_dir / 'console.log'}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
