"""Compile the two local verification JARs against an already-provisioned 26.3 server."""

import argparse
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile


def build(runtime, destination, javac):
    source = Path(__file__).resolve().parents[1]
    runtime = runtime.resolve()
    destination.mkdir(parents=True, exist_ok=True)
    minecraft = runtime / "versions/26.3/server-26.3.jar"
    carpet, = (runtime / "mods").glob("fabric-carpet-*.jar")
    mixin_extras, = (runtime / ".fabric/processedMods").glob("mixinextras-*.jar")
    dependencies = [minecraft, carpet, mixin_extras, *(runtime / "libraries").rglob("*.jar")]
    properties = dict(line.split("=", 1) for line in (source / "gradle.properties").read_text(encoding="utf-8").splitlines()
                      if line.startswith(("mod_version=", "minecraft_version=")))
    version = f"{properties['mod_version']}+mc{properties['minecraft_version']}"
    with tempfile.TemporaryDirectory(dir=destination) as temporary:
        work = Path(temporary)
        main = work / "main"
        for source_set, filename in (("main", "carpet-roe-fixed-storage.jar"),
                                     ("verification", "carpet-roe-fixed-storage-verification.jar")):
            root = source / "src" / source_set
            classes = work / source_set
            classes.mkdir()
            classpath = os.pathsep.join(str(path) for path in ([main] + dependencies))
            args = ["-proc:none", "--release", "25", "-encoding", "UTF-8", "-classpath", classpath,
                    "-d", str(classes), *map(str, sorted((root / "java").rglob("*.java")))]
            argfile = work / "javac.args"
            argfile.write_text("\n".join('"' + argument.replace("\\", "/") + '"' for argument in args), encoding="utf-8")
            subprocess.run([javac, f"@{argfile}"], check=True)
            with zipfile.ZipFile(destination / filename, "w", compression=zipfile.ZIP_DEFLATED) as jar:
                for entry in sorted(classes.rglob("*.class")):
                    jar.write(entry, entry.relative_to(classes).as_posix())
                resources = root / "resources"
                for entry in sorted(resources.rglob("*")):
                    if not entry.is_file():
                        continue
                    name = entry.relative_to(resources).as_posix()
                    if name == "fabric.mod.json" and source_set == "main":
                        descriptor = entry.read_text(encoding="utf-8").replace("${version}", version)
                        jar.writestr(name, descriptor)
                    else:
                        jar.write(entry, name)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runtime", type=Path)
    parser.add_argument("destination", type=Path)
    parser.add_argument("--javac", default="javac")
    options = parser.parse_args()
    build(options.runtime, options.destination, options.javac)
