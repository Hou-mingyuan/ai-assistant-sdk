#!/usr/bin/env python3
"""Build and verify a local, unsigned Service + Vue package pair from one committed tree."""

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import subprocess
import tarfile
import tempfile
from zipfile import BadZipFile, ZipFile


MANIFEST = "sdk-artifact-pair.json"
INPUTS = (
    "VERSION", "pom.xml", "ai-assistant-server/pom.xml", "ai-assistant-service/pom.xml",
    "ai-assistant-ui/package.json", "ai-assistant-ui/package-lock.json",
)
ROLES = ("serviceJar", "vueTarball")
HEX40 = re.compile(r"[0-9a-f]{40}\Z")
HEX64 = re.compile(r"[0-9a-f]{64}\Z")
VERSION = re.compile(r"[0-9]+\.[0-9]+\.[0-9]+(?:[-+][0-9A-Za-z.-]+)?\Z")


def check(condition, message):
    if not condition:
        raise ValueError(message)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def artifact_names(version):
    check(isinstance(version, str) and VERSION.fullmatch(version), "Unsupported SDK version")
    return {
        "serviceJar": f"ai-assistant-service-{version}.jar",
        "vueTarball": f"ai-assistant-vue-{version}.tgz",
    }


def check_package_metadata(role, stream, version):
    if role == "serviceJar":
        with ZipFile(stream) as jar:
            props = [n for n in jar.namelist() if n.endswith("/com.aiassistant/ai-assistant-service/pom.properties")]
            check(len(props) == 1 and jar.getinfo(props[0]).file_size <= 65536, "Missing Service Maven metadata")
            metadata = dict(line.split("=", 1) for line in jar.read(props[0]).decode("ascii").splitlines()
                            if "=" in line and not line.startswith("#"))
            check(metadata.get("groupId") == "com.aiassistant" and metadata.get("artifactId") == "ai-assistant-service"
                  and metadata.get("version") == version, "Service internal version or coordinate differs")
            check(f"BOOT-INF/lib/ai-assistant-spring-boot-starter-{version}.jar" in jar.namelist(),
                  "Service does not contain the matching Starter")
    else:
        with tarfile.open(fileobj=stream, mode="r:gz") as packed:
            member = packed.getmember("package/package.json")
            check(member.isfile() and member.size <= 65536, "Missing Vue package metadata")
            with packed.extractfile(member) as stream:
                metadata = json.load(stream)
            check(metadata.get("name") == "@ai-assistant/vue" and metadata.get("version") == version,
                  "Vue internal version or name differs")


def read_artifact(role, path, version, expected=None):
    check(path.is_file() and not path.is_symlink(), f"Expected local file: {path.name}")

    def identity(info):
        return info.st_dev, info.st_ino, info.st_size, info.st_ctime_ns, info.st_mtime_ns

    directory_entry_before = path.stat()
    with path.open("rb") as stream:
        before = os.fstat(stream.fileno())
        checksum = hashlib.file_digest(stream, "sha256").hexdigest()
        if expected is not None:
            check(checksum == expected["sha256"], f"SHA-256 mismatch: {path.name}")
            check(before.st_size == expected.get("bytes"), f"Size mismatch: {path.name}")
        # Use the same handle for identity, digest and internal metadata.
        stream.seek(0)
        check_package_metadata(role, stream, version)
        # Windows may report different inode/device representations for a
        # handle versus a path. Either observation must remain stable.
        check(identity(before) == identity(os.fstat(stream.fileno()))
              and identity(directory_entry_before) == identity(path.stat())
              and before.st_size == directory_entry_before.st_size,
              f"File changed while verifying: {path.name}")
        return {"file": path.name, "sha256": checksum, "bytes": before.st_size}


def verify(manifest_path, expected_commit, expected_manifest_sha=None):
    check(not manifest_path.is_symlink(), "The manifest must be a regular file")
    manifest = manifest_path.resolve(strict=True)
    check(HEX40.fullmatch(expected_commit), "Provide a full expected Git commit independently of the manifest")
    with manifest.open("rb") as stream:
        raw = stream.read(65537)
    check(len(raw) <= 65536, "Manifest is unexpectedly large")
    manifest_sha = hashlib.sha256(raw).hexdigest()
    if expected_manifest_sha is not None:
        check(HEX64.fullmatch(expected_manifest_sha) and manifest_sha == expected_manifest_sha,
              "Manifest SHA-256 does not match the trusted value")
    data = json.loads(raw)
    check(data.get("schema") == 1 and data.get("kind") == "localUnsignedSdkPair", "Unsupported manifest")
    source = data.get("source", {})
    check(HEX40.fullmatch(source.get("commit", "")) and HEX40.fullmatch(source.get("tree", ""))
          and HEX64.fullmatch(source.get("exportSha256", "")), "Invalid committed source record")
    check(source["commit"] == expected_commit, "Manifest source commit does not match the expected commit")
    inputs = source.get("inputsSha256", {})
    check(set(inputs) == set(INPUTS) and all(HEX64.fullmatch(value) for value in inputs.values()),
          "Incomplete source input record")
    version = data.get("version")
    names = artifact_names(version)
    artifacts = data.get("artifacts", {})
    check(set(artifacts) == set(ROLES), "Expected exactly the Service JAR and Vue TGZ roles")
    for role, filename in names.items():
        record = artifacts[role]
        check(record.get("file") == filename and HEX64.fullmatch(record.get("sha256", "")),
              f"Invalid record for {role}")
        read_artifact(role, manifest.parent / filename, version, record)
    return data, manifest_sha


def tool(name):
    found = shutil.which(name)
    check(found, f"{name} is required on PATH")
    return Path(found).resolve(strict=True)


def run(argv, cwd, env=None, capture=False):
    command = list(map(str, argv))
    if os.name == "nt" and command[0].lower().endswith((".cmd", ".bat")):
        check(not any(re.search(r'[%!^&|<>"\r\n]', item) for item in command),
              "Windows build paths must not contain command metacharacters")
        system = Path(os.environ["SystemRoot"])
        command = [str(system / "System32" / "cmd.exe"), "/d", "/c", "call", *command]
    completed = subprocess.run(command, cwd=cwd, env=env, check=True, stdin=subprocess.DEVNULL,
                               stdout=subprocess.PIPE if capture else None, text=capture,
                               creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    return completed.stdout.strip() if capture else None


def unpack_commit(zip_path, destination):
    with ZipFile(zip_path) as archive:
        for entry in archive.infolist():
            path = PurePosixPath(entry.filename)
            check(not path.is_absolute() and ".." not in path.parts and "\\" not in entry.filename
                  and ":" not in entry.filename and not stat.S_ISLNK(entry.external_attr >> 16),
                  "Unexpected path or symlink in committed source archive")
        archive.extractall(destination)


def export_commit(git, repository, commit, work):
    # Reuse only the repository's object bytes. Its refs/replace, local
    # .git/info/attributes, config, working tree and ambient GIT_* are not
    # inputs to this archive.
    home, template, bare = (work / name for name in ("git-home", "git-template", "archive.git"))
    home.mkdir()
    template.mkdir()
    attrs, config = work / "empty-attributes", work / "empty-git-config"
    attrs.touch()
    config.touch()
    keep = {"SYSTEMROOT", "WINDIR", "OS", "PATHEXT", "COMSPEC", "SYSTEMDRIVE", "LANG", "LC_ALL"}
    clean = {name: value for name, value in os.environ.items() if name.upper() in keep}
    clean.update(HOME=str(home), USERPROFILE=str(home), GIT_CONFIG_NOSYSTEM="1",
                 GIT_CONFIG_GLOBAL=str(config), GIT_ATTR_NOSYSTEM="1",
                 GIT_NO_REPLACE_OBJECTS="1", GIT_TERMINAL_PROMPT="0")
    prefix = [git, "--no-replace-objects", "-c", f"core.attributesFile={attrs}"]
    objects = Path(run([*prefix, "rev-parse", "--path-format=absolute", "--git-path", "objects"],
                       repository, clean, capture=True)).resolve(strict=True)
    check(objects.is_dir() and os.pathsep not in str(objects), "Expected one local Git object directory")
    run([*prefix, "init", "--bare", "--object-format=sha1", f"--template={template}", bare], work, clean)
    isolated = clean | {"GIT_ALTERNATE_OBJECT_DIRECTORIES": str(objects)}
    own_git = [*prefix, f"--git-dir={bare}"]
    check(run([*own_git, "rev-parse", "--verify", commit + "^{commit}"], work, isolated, capture=True) == commit,
          "Commit not present in the local repository objects")
    tree = run([*own_git, "rev-parse", commit + "^{tree}"], work, isolated, capture=True)
    archive = work / "source.zip"
    run([*own_git, "archive", "--format=zip", f"--output={archive}", commit], work, isolated)
    return tree, archive


def build(config):
    commit = config.commit.lower()
    check(HEX40.fullmatch(commit), "Use a full 40-character Git commit, not HEAD or a branch name")
    repository = config.source.resolve(strict=True)
    maven_cache = config.maven_cache.resolve(strict=True)
    npm_cache = config.npm_cache.resolve(strict=True)
    check(repository.is_dir() and maven_cache.is_dir() and npm_cache.is_dir(), "Source/cache directories are required")
    output = config.output.resolve()
    check(not config.output.exists() and not config.output.is_symlink() and output.parent.is_dir(),
          "Output must be a new directory beneath an existing parent")
    git, java, npm, mvn = map(tool, ("git", "java", "npm.cmd" if os.name == "nt" else "npm",
                                    "mvn.cmd" if os.name == "nt" else "mvn"))
    parent = Path(tempfile.gettempdir()).resolve()
    with tempfile.TemporaryDirectory(prefix="ai-assistant-sdk-pair-", dir=parent) as owned:
        work = Path(owned).resolve()
        check(work.parent == parent and work.name.startswith("ai-assistant-sdk-pair-"), "Unexpected scratch directory")
        tree, archive = export_commit(git, repository, commit, work)
        source, home, tmp, packed = (work / name for name in ("source", "home", "tmp", "packed"))
        for directory in (source, home, tmp, packed):
            directory.mkdir()
        unpack_commit(archive, source)
        version = (source / "VERSION").read_text(encoding="utf-8").strip()
        names = artifact_names(version)
        hashes = {name: digest(source / name) for name in INPUTS}

        # Dependencies must already be cached. Do not inherit registry settings,
        # provider keys or Maven options, and do not use any publish/install goal.
        settings = work / "settings.xml"
        settings.write_text('<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0"/>', encoding="ascii")
        npm_user, npm_global = work / "user.npmrc", work / "global.npmrc"
        npm_user.touch()
        npm_global.touch()
        keep = {"SYSTEMROOT", "WINDIR", "OS", "PATHEXT", "COMSPEC", "SYSTEMDRIVE", "LANG", "LC_ALL"}
        env = {name: value for name, value in os.environ.items() if name.upper() in keep}
        node = tool("node")
        system = Path(os.environ.get("SystemRoot", "C:/Windows"))
        platform_dirs = (system / "System32", system) if os.name == "nt" else (Path("/usr/bin"), Path("/bin"))
        env.update(PATH=os.pathsep.join(map(str, (java.parent, node.parent, npm.parent, mvn.parent, *platform_dirs))),
                   JAVA_HOME=str(java.parent.parent), HOME=str(home), USERPROFILE=str(home),
                   APPDATA=str(home), LOCALAPPDATA=str(home), TEMP=str(tmp), TMP=str(tmp), TMPDIR=str(tmp),
                   MAVEN_SKIP_RC="1", NPM_CONFIG_USERCONFIG=str(npm_user), NPM_CONFIG_GLOBALCONFIG=str(npm_global),
                   NPM_CONFIG_CACHE=str(npm_cache), NPM_CONFIG_OFFLINE="true",
                   HTTP_PROXY="http://127.0.0.1:1", HTTPS_PROXY="http://127.0.0.1:1", ALL_PROXY="http://127.0.0.1:1",
                   NO_PROXY="127.0.0.1,localhost,::1")
        run([mvn, "-o", "-B", "-ntp", "-s", settings, "-gs", settings,
             f"-Dmaven.repo.local={maven_cache}", "-pl", "ai-assistant-service", "-am", "-DskipTests", "package"], source, env)
        ui = source / "ai-assistant-ui"
        run([npm, "ci", "--offline", "--ignore-scripts", "--no-audit", "--no-fund"], ui, env)
        run([npm, "run", "build:publish"], ui, env)
        run([npm, "pack", "--offline", "--ignore-scripts", "--pack-destination", packed], ui, env)
        files = {
            "serviceJar": source / "ai-assistant-service" / "target" / names["serviceJar"],
            "vueTarball": packed / names["vueTarball"],
        }
        records = {}
        for role, path in files.items():
            records[role] = read_artifact(role, path, version)
        data = {
            "schema": 1, "kind": "localUnsignedSdkPair", "version": version,
            "source": {"commit": commit, "tree": tree, "exportSha256": digest(archive), "inputsSha256": hashes},
            "artifacts": records,
        }

        # Do not replace any existing output or any external file on failure.
        created = []
        output.mkdir()
        try:
            for path in files.values():
                target = output / path.name
                with path.open("rb") as incoming, target.open("xb") as saved:
                    created.append(target)
                    shutil.copyfileobj(incoming, saved)
            manifest = output / MANIFEST
            with manifest.open("x", encoding="utf-8") as stream:
                created.append(manifest)
                json.dump(data, stream, indent=2, sort_keys=True)
                stream.write("\n")
            return verify(manifest, commit)
        except Exception:
            for item in created:
                item.unlink(missing_ok=True)
            output.rmdir()
            raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest="mode", required=True)
    make = modes.add_parser("build", help="build an immutable local Git commit offline; never publish")
    make.add_argument("--source", type=Path, required=True)
    make.add_argument("--commit", required=True)
    make.add_argument("--maven-cache", type=Path, required=True)
    make.add_argument("--npm-cache", type=Path, required=True)
    make.add_argument("--output", type=Path, required=True)
    inspect = modes.add_parser("verify", help="verify files against a separately trusted manifest")
    inspect.add_argument("--manifest", type=Path, required=True)
    inspect.add_argument("--expected-commit", required=True)
    inspect.add_argument("--manifest-sha256", help="Optional manifest digest received through a trusted channel")
    args = parser.parse_args()
    try:
        data, manifest_sha = (build(args) if args.mode == "build"
                              else verify(args.manifest, args.expected_commit.lower(),
                                          None if args.manifest_sha256 is None else args.manifest_sha256.lower()))
    except (ValueError, OSError, KeyError, TypeError, AttributeError, BadZipFile, tarfile.TarError, subprocess.SubprocessError) as error:
        parser.exit(1, f"SDK pair rejected: {error}\n")
    summary = {"commit": data["source"]["commit"], "version": data["version"],
               "manifestSha256": manifest_sha, "artifacts": {role: entry["sha256"] for role, entry in data["artifacts"].items()}}
    print("Verified local unsigned SDK pair (trust the source of the manifest):")
    print(json.dumps(summary, sort_keys=True))


if __name__ == "__main__":
    main()
