#!/usr/bin/env python3
"""Verify an owned, packaged Starter against a fresh, local PostgreSQL fixture."""

import argparse
import hashlib
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import stat
import subprocess
import tempfile
from zipfile import ZipFile


PREFIX = "ai-assistant-scope-fixture-"
OS_ENV = {"SYSTEMROOT", "WINDIR", "COMSPEC", "PATHEXT", "LANG", "LC_ALL"}


def command(argv, work, env, secrets_to_hide, timeout=60):
    # pg_ctl may leave a Windows child holding an inherited pipe. An owned
    # file allows us to wait for the launcher without waiting for the server.
    output = work / ("command-" + secrets.token_hex(5) + ".log")
    with output.open("wb") as stream:
        result = subprocess.run(
            [str(value) for value in argv], cwd=work, env=env,
            stdin=subprocess.DEVNULL, stdout=stream, stderr=subprocess.STDOUT,
            timeout=timeout, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
    text = output.read_text(encoding="utf-8", errors="replace")
    if result.returncode:
        for secret in secrets_to_hide:
            text = text.replace(secret, "<synthetic>")
        raise RuntimeError(f"{Path(argv[0]).name} failed ({result.returncode}):\n{text[-6000:]}")
    return text


def java_tools():
    tools = []
    for name in ("java", "javac"):
        found = shutil.which(name)
        if not found:
            raise ValueError("A local Java 21+ JDK with javac is required")
        tools.append(Path(found).resolve())
    if tools[0].parent != tools[1].parent:
        raise ValueError("Use java and javac from the same local JDK")
    return tools


def extract_pinned_runtime(jar, digest, work, libs):
    # Keep the identity check and ZIP reads on the same owned snapshot even
    # if another local build replaces the original path after preflight.
    snapshot = work / "service-verified.jar"
    try:
        with jar.open("rb") as source, snapshot.open("xb") as target:
            shutil.copyfileobj(source, target)
        snapshot.chmod(stat.S_IREAD)
        with snapshot.open("rb") as stream:
            if hashlib.file_digest(stream, "sha256").hexdigest() != digest:
                raise ValueError("Service JAR snapshot changed after SHA-256 preflight")
            stream.seek(0)
            with ZipFile(stream) as archive:
                for name in archive.namelist():
                    if re.fullmatch(r"BOOT-INF/lib/[A-Za-z0-9_.-]+\.jar", name):
                        with archive.open(name) as source, (libs / Path(name).name).open("wb") as target:
                            shutil.copyfileobj(source, target)
    finally:
        if snapshot.exists():
            snapshot.chmod(stat.S_IREAD | stat.S_IWRITE)
            snapshot.unlink()


def main():
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("--service-jar", type=Path, required=True)
    args.add_argument("--sha256", required=True, help="Expected SHA-256 of the trusted local Service JAR")
    args.add_argument("--postgres-bin", type=Path, required=True)
    config = args.parse_args()
    jar = config.service_jar.resolve(strict=True)
    pg = config.postgres_bin.resolve(strict=True)
    with jar.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != config.sha256.lower():
            raise ValueError("Service JAR hash did not match the expected SHA-256")
    suffix = ".exe" if os.name == "nt" else ""
    init, ctl, postgres = (pg / (name + suffix) for name in ("initdb", "pg_ctl", "postgres"))
    if not all(path.is_file() for path in (init, ctl, postgres)):
        raise ValueError("Pass the local PostgreSQL bin directory with initdb, pg_ctl, and postgres")
    java, javac = java_tools()

    parent = Path(tempfile.gettempdir()).resolve()
    work = Path(tempfile.mkdtemp(prefix=PREFIX, dir=parent)).resolve()
    home, tmp, libs, data = (work / name for name in ("home", "tmp", "libs", "db"))
    bootstrap, reader, signing = (secrets.token_hex(24) for _ in range(3))
    hidden = (bootstrap, reader, signing)
    env = {k: v for k, v in os.environ.items() if k.upper() in OS_ENV}
    sysroot = Path(env.get("SYSTEMROOT", "C:/Windows"))
    path = (java.parent, pg, sysroot / "System32", sysroot) if os.name == "nt" else (java.parent, pg, Path("/usr/bin"), Path("/bin"))
    sink = "http://127.0.0.1:1"
    env.update(PATH=os.pathsep.join(map(str, path)), HOME=str(home), USERPROFILE=str(home),
               LOCALAPPDATA=str(home), APPDATA=str(home), TMP=str(tmp), TEMP=str(tmp), TMPDIR=str(tmp),
               HTTP_PROXY=sink, HTTPS_PROXY=sink, ALL_PROXY=sink, NO_PROXY="127.0.0.1,localhost,::1")
    ran = False
    try:
        for path in (home, tmp, libs):
            path.mkdir()
        extract_pinned_runtime(jar, config.sha256.lower(), work, libs)
        if not list(libs.glob("postgresql-*.jar")) or not list(libs.glob("ai-assistant-spring-boot-starter-*.jar")):
            raise ValueError("Pass the packaged Service JAR with the Starter and PostgreSQL runtime")
        cp = os.pathsep.join((str(work), str(libs / "*")))
        java_source = Path(__file__).resolve().with_name("SqlMigrationHost.java")
        command([javac, "-encoding", "UTF-8", "--release", "21", "-proc:none", "-cp", cp,
                 "-d", work, java_source], work, env, hidden)

        password = work / "init.pw"
        password.write_text(bootstrap + "\n", encoding="ascii")
        try:
            command([init, "-D", data, "-U", "scope_fixture_bootstrap", "--locale=C", "--encoding=UTF8",
                     "--auth=scram-sha-256", "--pwfile=" + str(password)], work, env, hidden)
        finally:
            password.unlink(missing_ok=True)
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as reserved:
            reserved.bind(("127.0.0.1", 0))
            port = reserved.getsockname()[1]
        command([ctl, "-D", data, "-l", work / "postgres.log", "-w", "-t", "30", "-o",
                 f"-h 127.0.0.1 -p {port} -c ssl=off -c max_connections=8", "start"], work, env, hidden)
        url = f"jdbc:postgresql://127.0.0.1:{port}/postgres"
        isolated = env | {
            "AI_ASSISTANT_DATABASE_PASSWORD": reader, "AI_ASSISTANT_ACCESS_TOKEN": signing,
            "ONLY_LOCAL_FIXTURE_BOOTSTRAP_PASSWORD": bootstrap, "ONLY_LOCAL_FIXTURE_DATABASE": url,
            "ONLY_LOCAL_FIXTURE_HMAC_SECRET": signing,
        }
        out = command([java, "-Dfile.encoding=UTF-8", f"-Duser.home={home}", f"-Djava.io.tmpdir={tmp}",
                       "-Djava.net.useSystemProxies=false", "-Dhttp.proxyHost=127.0.0.1", "-Dhttp.proxyPort=1",
                       "-Dhttps.proxyHost=127.0.0.1", "-Dhttps.proxyPort=1", "-Dhttp.nonProxyHosts=localhost|127.*|[::1]",
                       "-cp", cp, "SqlMigrationHost", "--server.address=127.0.0.1", "--server.port=0",
                       "--ai-assistant.context-path=/auth-scope", "--ai-assistant.provider=demo",
                       "--ai-assistant.model=demo-local", "--ai-assistant.api-key=", "--ai-assistant.auth-mode=hmac",
                       "--ai-assistant.database.enabled=true", "--ai-assistant.database.tenant=fixture-verified-tenant",
                       "--ai-assistant.database.schema=scoped_orders", f"--ai-assistant.database.url={url}",
                       "--ai-assistant.database.username=scope_fixture_reader", "--ai-assistant.knowledge.enabled=false",
                       "--ai-assistant.warmup-enabled=false", "--ai-assistant.websocket-enabled=false",
                       "--ai-assistant.rate-limit=0", "--ai-assistant.rate-limit-distributed=false",
                       "--ai-assistant.url-fetch-enabled=false"], work, isolated, hidden, timeout=95)
        result = [line for line in out.splitlines() if line.startswith("MIGRATION_SQL_OK ")]
        if len(result) != 1:
            raise RuntimeError("Expected one complete migration proof")
        ran = True
        print(result[0])
    finally:
        if (data / "postmaster.pid").is_file():
            command([ctl, "-D", data, "-w", "-m", "fast", "-t", "30", "stop"], work, env, hidden)
        if (data / "postmaster.pid").exists():
            raise RuntimeError("The owned temporary database has not stopped; its directory was retained")
        if work.parent != parent or not work.name.startswith(PREFIX):
            raise RuntimeError("Fixture cleanup target was outside the owned temporary directory")
        shutil.rmtree(work)
        if ran:
            print("isolated PostgreSQL stopped and temporary fixture removed")


if __name__ == "__main__":
    main()
