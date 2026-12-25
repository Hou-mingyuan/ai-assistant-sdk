"""Verify installed Java and Vue consumers against both local JARs and a recording model fixture."""
import argparse
import base64
import hashlib
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import tempfile
import threading
import time
from zipfile import ZipFile

HERE = Path(__file__).resolve().parent
TURNS = json.loads((HERE / "turns.json").read_bytes())


def require(valid, message):
    if not valid:
        raise RuntimeError(message)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def expected_calls():
    history = []
    for i, turn in enumerate(TURNS):
        if turn.get("clear"):
            history = []
        previous = [] if turn.get("separate") else history[-12:]
        message = {"role": "user", "content": turn.get("modelQuestion", turn["question"])}
        yield (previous + [message], bool(i % 2), turn["answer"])
        if not turn.get("separate"):
            history += [message, {"role": "assistant", "content": turn["answer"]}]


class Fixture(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, code, data, stream=False):
        content = (data if stream else json.dumps(data, ensure_ascii=False)).encode()
        self.send_response(code)
        self.send_header("Content-Type", "text/event-stream" if stream else "application/json")
        self.send_header("Content-Length", str(len(content)))
        self.end_headers()
        self.wfile.write(content)

    def do_GET(self):
        if self.path not in ("/models", "/v1/models"):
            self.server.unexpected.append("GET")
            return self.reply(404, {})
        self.reply(200, {"data": [{"id": "fixture-chat"}]})

    def do_POST(self):
        if self.path not in ("/chat/completions", "/v1/chat/completions"):
            self.server.unexpected.append("POST")
            return self.reply(404, {})
        length = int(self.headers.get("Content-Length", "0"))
        if not 0 < length < 500000:
            self.server.unexpected.append("size")
            return self.reply(400, {})
        body = json.loads(self.rfile.read(length))
        messages = body.get("messages", [])
        # The SDK may prepend the active service's system prompt, never another dialogue.
        if messages and messages[0].get("role") == "system":
            system = messages[0]["content"]
            if any(turn[key] in system for turn in TURNS for key in ("question", "answer")):
                self.server.unexpected.append("dialogue in system")
            messages = messages[1:]
        streaming = body.get("stream") is True
        self.server.received.append((messages, streaming))
        last = messages[-1].get("content") if messages else None
        if "sample@example.invalid" in json.dumps(body, ensure_ascii=False):
            self.server.unexpected.append("unmasked synthetic address")
        answer = next((t["answer"] for t in TURNS
                       if t.get("modelQuestion", t["question"]) == last), "Unexpected prompt")
        if streaming:
            parts = [answer[:1], answer[1:]]
            wire = "".join(
                "data: " + json.dumps({"choices": [{"index": 0, "delta": {"content": part}}]},
                                     ensure_ascii=False) + "\n\n" for part in parts
            )
            return self.reply(200, wire + "data: [DONE]\n\n", True)
        self.reply(200, {"choices": [{"message": {"role": "assistant", "content": answer}}]})


def check_anonymous_sessions(port):
    """Exercise all saved-session routes before any model or user traffic."""
    headers = {"Content-Type": "application/json", "X-AI-Token": "shared-fixture",
               "X-User-Id": "synthetic-owner", "X-Tenant-Id": "synthetic-tenant"}
    results = []
    for method, suffix in (("GET", ""), ("POST", ""), ("GET", "/sample"),
                           ("PUT", "/sample"), ("DELETE", "/sample")):
        conn = HTTPConnection("127.0.0.1", int(port), timeout=10)
        try:
            data = b'{"title":"local-fixture"}' if method in ("POST", "PUT") else None
            conn.request(method, "/ai-assistant/sessions" + suffix, data, headers)
            response = conn.getresponse()
            body = response.read()
            require(response.status == 401 and b"local-fixture" not in body,
                    f"Unexpected anonymous session response for {method}: {response.status}")
            results.append(response.status)
        finally:
            conn.close()
    return results


def launch(app, jar, scratch, env, upstream, javacp, node_script):
    work = scratch / app
    work.mkdir()
    args = [
        "java", "-Dfile.encoding=UTF-8", f"-Duser.home={work}", f"-Djava.io.tmpdir={work}",
        "-Djava.net.useSystemProxies=false", "-Dhttp.proxyHost=127.0.0.1", "-Dhttp.proxyPort=1",
        "-Dhttps.proxyHost=127.0.0.1", "-Dhttps.proxyPort=1", "-Dhttp.nonProxyHosts=127.*|localhost",
        "-jar", jar, "--server.address=127.0.0.1", "--server.port=0",
        "--ai-assistant.provider=openai", "--ai-assistant.api-key=synthetic-local",
        f"--ai-assistant.base-url=http://127.0.0.1:{upstream.server_port}/v1",
        "--ai-assistant.model=fixture-chat", "--ai-assistant.access-token=",
        "--ai-assistant.knowledge.enabled=false", "--ai-assistant.database.enabled=false",
        "--ai-assistant.url-fetch-enabled=false", "--ai-assistant.warmup-enabled=false",
        "--ai-assistant.rate-limit=0", "--ai-assistant.rate-limit-distributed=false",
    ]
    log = work / "local.log"
    proof = {}
    with log.open("wb") as writer:
        proc = subprocess.Popen(args, cwd=work, env=env, stdout=writer, stderr=subprocess.STDOUT)
        try:
            deadline = time.monotonic() + 90
            while True:
                lines = log.read_text(encoding="utf-8", errors="replace")
                match = re.search(r"Tomcat started on port (\d+) ", lines)
                if match and "Started " in lines:
                    break
                require(proc.poll() is None and time.monotonic() < deadline,
                        f"{app}: failed to start the packaged service")
                time.sleep(0.25)
            before = len(upstream.received)
            proof["anonymousSessions"] = check_anonymous_sessions(match[1])
            require(len(upstream.received) == before, "Anonymous session request reached a model")
            for kind, command in (
                ("JAVA", ["java", "-Dfile.encoding=UTF-8", "-cp", javacp, "ConversationProbe"]),
                ("VUE", ["node", node_script]),
            ):
                offset = len(upstream.received)
                completed = subprocess.run([*command, match[1], HERE / "turns.json"], check=False,
                                           cwd=work, env=env, capture_output=True, timeout=90)
                if completed.returncode:
                    raise RuntimeError(f"{app}/{kind}: {completed.stderr.decode('utf-8', 'replace')[-900:]}")
                require(f"CONVERSATION_{kind}_OK".encode() in completed.stdout, "Missing consumer proof")
                calls = upstream.received[offset:]
                require(len(calls) == len(TURNS), f"{app}/{kind}: got {len(calls)} requests")
                for idx, ((actual, streamed), (expected, stream, _)) in enumerate(zip(calls, expected_calls())):
                    require(actual == expected and streamed == stream,
                            f"{app}/{kind} turn {idx+1}: expected {len(expected)} messages, "
                            f"got {len(actual)}. Wrong history, order, content or operation.")
                proof[kind] = [len(messages) for messages, _ in calls]
        finally:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()
    return proof


def check_install(archive, local):
    expected = set()
    with tarfile.open(archive, "r:gz") as tar:
        for member in tar:
            if member.isdir():
                continue
            path = Path(member.name)
            require(member.isfile() and path.parts[0] == "package" and ".." not in path.parts,
                    "Unexpected SDK archive entry")
            target = local.joinpath(*path.parts[1:])
            require(target not in expected and target.resolve(strict=True) == target
                    and target.is_relative_to(local), "Unexpected SDK installation path")
            with tar.extractfile(member) as stream:
                require(hashlib.file_digest(stream, "sha256").hexdigest() == digest(target),
                        "Installed SDK content differs from the supplied tarball")
            expected.add(target)
    require(expected and expected == {p for p in local.rglob("*") if p.is_file()},
            "Installed SDK file list differs from the tarball")


def run(reactor, consumer):
    version = (reactor / "VERSION").read_text(encoding="utf-8").strip()
    require(re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-[\w.-]+)?", version), "Unexpected version")
    jars = {name: reactor / f"ai-assistant-{name}/target/ai-assistant-{name}-{version}.jar"
            for name in ("client", "demo", "service")}
    archive = consumer / f"ai-assistant-vue-{version}.tgz"
    local = consumer / "node_modules/@ai-assistant/vue"
    require(local.resolve(strict=True) == local and
            json.loads((local / "package.json").read_bytes())["version"] == version,
            "Use an isolated consumer with the same version installed from the tarball")
    lock = json.loads((consumer / "package-lock.json").read_bytes())
    integrity = "sha512-" + base64.b64encode(hashlib.sha512(archive.read_bytes()).digest()).decode()
    require(lock["packages"]["node_modules/@ai-assistant/vue"]["integrity"] == integrity,
            "The installed package lock must point to the supplied tarball")
    check_install(archive, local)
    proof = {"provider": "loopback-fixture", "version": version,
             "sha256": {p.name: digest(p) for p in (*jars.values(), archive)}}
    with tempfile.TemporaryDirectory(prefix="chat-check-", dir=consumer) as tmp:
        scratch = Path(tmp)
        env = {k: v for k, v in os.environ.items() if k.upper() in {
            "SYSTEMROOT", "WINDIR", "COMSPEC", "PATH", "PATHEXT", "JAVA_HOME", "LANG", "LC_ALL"}}
        env.update(HOME=tmp, USERPROFILE=tmp, TEMP=tmp, TMP=tmp, TMPDIR=tmp, NO_PROXY="127.0.0.1,localhost",
                   HTTP_PROXY="http://127.0.0.1:1", HTTPS_PROXY="http://127.0.0.1:1")
        cp = [tmp, str(jars["client"])]
        with ZipFile(jars["service"]) as service:
            for name in ("annotations", "core", "databind"):
                found = [p for p in service.namelist() if
                         re.fullmatch(rf"BOOT-INF/lib/jackson-{name}-2\.[\w.-]+\.jar", p)]
                require(len(found) == 1, f"Expected one Jackson {name} runtime")
                target = scratch / Path(found[0]).name
                target.write_bytes(service.read(found[0]))
                cp.append(str(target))
        javacp = os.pathsep.join(cp)
        subprocess.run(["javac", "--release", "21", "-encoding", "UTF-8", "-proc:none", "-cp", javacp,
                        "-sourcepath", tmp, "-d", tmp, HERE / "ConversationProbe.java"],
                       check=True, timeout=60, cwd=scratch, env=env)
        node_script = scratch / "consumer.mjs"
        shutil.copyfile(HERE / "consumer.mjs", node_script)
        with ThreadingHTTPServer(("127.0.0.1", 0), Fixture) as upstream:
            upstream.received, upstream.unexpected = [], []
            thread = threading.Thread(target=upstream.serve_forever, daemon=True)
            thread.start()
            try:
                for app in ("demo", "service"):
                    proof[app] = launch(app, jars[app], scratch, env, upstream, javacp, node_script)
                require(not upstream.unexpected and len(upstream.received) == 4 * len(TURNS),
                        "Unexpected fixture traffic")
                proof["checkedRequests"] = len(upstream.received)
                proof["maskedAddressInPromptAndHistory"] = True
            finally:
                upstream.shutdown()
                thread.join(timeout=5)
        for artifact in (*jars.values(), archive):
            require(proof["sha256"][artifact.name] == digest(artifact), "Artifact changed during test")
        check_install(archive, local)
    return proof


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reactor", type=Path, required=True)
    parser.add_argument("--consumer", type=Path, required=True)
    options = parser.parse_args()
    print(json.dumps(run(options.reactor.resolve(strict=True), options.consumer.resolve(strict=True)), indent=2))
