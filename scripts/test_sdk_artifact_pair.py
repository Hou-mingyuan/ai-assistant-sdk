"""Small deterministic tests; no Maven, npm, model, or PostgreSQL process."""

import hashlib
import io
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import tarfile
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile


PAIR = runpy.run_path(str(Path(__file__).with_name("sdk-artifact-pair.py")))
CURRENT = "a" * 40


def write_jar(path, marker):
    with ZipFile(path, "w") as jar:
        jar.writestr("META-INF/maven/com.aiassistant/ai-assistant-service/pom.properties",
                     "groupId=com.aiassistant\nartifactId=ai-assistant-service\nversion=1.0.1\n")
        jar.writestr("BOOT-INF/lib/ai-assistant-spring-boot-starter-1.0.1.jar", marker)


def write_vue(path, marker):
    with tarfile.open(path, "w:gz") as tgz:
        files = {"package/package.json": b'{"name":"@ai-assistant/vue","version":"1.0.1"}',
                 "package/dist/style.css": marker.encode("utf-8")}
        for name, value in files.items():
            entry = tarfile.TarInfo(name)
            entry.size = len(value)
            tgz.addfile(entry, io.BytesIO(value))


class ArtifactPairTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="artifact-pair-test-")
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.manifest = self.directory / PAIR["MANIFEST"]
        names = PAIR["artifact_names"]("1.0.1")
        self.jar = self.directory / names["serviceJar"]
        self.tgz = self.directory / names["vueTarball"]
        write_jar(self.jar, "new-jar")
        write_vue(self.tgz, "new-vue")
        self.record = {"schema": 1, "kind": "localUnsignedSdkPair", "version": "1.0.1",
                       "source": {"commit": CURRENT, "tree": "b" * 40, "exportSha256": "c" * 64,
                                  "inputsSha256": {name: "d" * 64 for name in PAIR["INPUTS"]}},
                       "artifacts": {role: {"file": name, "sha256": PAIR["digest"](self.directory / name),
                                            "bytes": (self.directory / name).stat().st_size}
                                     for role, name in names.items()}}
        self.write_manifest()

    def write_manifest(self):
        self.manifest.write_text(json.dumps(self.record), encoding="utf-8")

    def test_matches_a_trusted_manifest_and_expected_commit(self):
        thumbprint = hashlib.sha256(self.manifest.read_bytes()).hexdigest()
        self.assertEqual(PAIR["verify"](self.manifest, CURRENT, thumbprint), (self.record, thumbprint))

    def test_stale_pair_and_old_matching_manifest_are_not_the_requested_commit(self):
        with self.assertRaisesRegex(ValueError, "source commit does not match"):
            PAIR["verify"](self.manifest, "e" * 40)

    def test_rejects_substitution_of_the_same_named_and_versioned_service(self):
        write_jar(self.jar, "old-jar")
        with self.assertRaisesRegex(ValueError, "SHA-256 mismatch: ai-assistant-service"):
            PAIR["verify"](self.manifest, CURRENT)

    def test_rejects_substitution_of_the_same_named_and_versioned_vue_package(self):
        write_vue(self.tgz, "old-vue")
        with self.assertRaisesRegex(ValueError, "SHA-256 mismatch: ai-assistant-vue"):
            PAIR["verify"](self.manifest, CURRENT)

    def test_rejects_rewritten_manifest_when_original_digest_is_pinned(self):
        thumbprint = PAIR["digest"](self.manifest)
        self.record["source"]["commit"] = "e" * 40
        self.write_manifest()
        with self.assertRaisesRegex(ValueError, "Manifest SHA-256 does not match"):
            PAIR["verify"](self.manifest, "e" * 40, thumbprint)

    def test_never_reads_an_unexpected_path_from_the_manifest(self):
        self.record["artifacts"]["serviceJar"]["file"] = "../outside.jar"
        self.write_manifest()
        with self.assertRaisesRegex(ValueError, "Invalid record for serviceJar"):
            PAIR["verify"](self.manifest, CURRENT)

    def test_requires_a_full_commit(self):
        with self.assertRaisesRegex(ValueError, "full expected Git commit"):
            PAIR["verify"](self.manifest, "HEAD")


@unittest.skipUnless(shutil.which("git"), "requires local Git")
class ArchiveSourceTest(unittest.TestCase):
    def test_export_ignores_dirty_files_replace_refs_and_local_archive_attributes(self):
        with tempfile.TemporaryDirectory(prefix="artifact-pair-archive-test-") as temporary:
            work = Path(temporary).resolve()
            git = Path(shutil.which("git")).resolve(strict=True)
            repo, owned, template = (work / name for name in ("origin", "fixture", "empty-template"))
            for directory in (repo, owned, template):
                directory.mkdir()
            config = work / "empty-git-config"
            config.touch()
            env = {key: value for key, value in os.environ.items() if not key.upper().startswith("GIT_")}
            env.update(GIT_CONFIG_GLOBAL=str(config), GIT_CONFIG_NOSYSTEM="1", GIT_ATTR_NOSYSTEM="1")

            def cmd(*args):
                command = [git, "-c", "user.name=SDK fixture", "-c", "user.email=fixture@example.invalid",
                           "-c", "commit.gpgSign=false", *args]
                return subprocess.check_output(command, cwd=repo, env=env, stderr=subprocess.DEVNULL)

            cmd("init", "--object-format=sha1", f"--template={template}")
            mark, informative = repo / "mark.txt", repo / "committed.txt"
            mark.write_bytes(b"committed-A")
            informative.write_bytes(b"this file is tracked")
            cmd("add", "--", "mark.txt", "committed.txt")
            cmd("commit", "-m", "fixture A")
            first = cmd("rev-parse", "HEAD").decode().strip()
            first_tree = cmd("rev-parse", "HEAD^{tree}").decode().strip()
            mark.write_bytes(b"committed-B")
            cmd("commit", "-am", "fixture B")
            second = cmd("rev-parse", "HEAD").decode().strip()
            cmd("replace", first, second)
            info = repo / ".git" / "info"
            info.mkdir(exist_ok=True)
            (info / "attributes").write_bytes(b"committed.txt export-ignore\n")
            mark.write_bytes(b"uncommitted-worktree")

            # Prove the synthetic negative really modifies a conventional archive.
            with ZipFile(io.BytesIO(cmd("archive", "--format=zip", first))) as external_archive:
                self.assertEqual(external_archive.read("mark.txt"), b"committed-B")
                self.assertNotIn("committed.txt", external_archive.namelist())

            with patch.dict(os.environ, {"GIT_OBJECT_DIRECTORY": str(work / "wrong-objects"),
                                         "GIT_DIR": str(work / "wrong-repo"), "GIT_NO_REPLACE_OBJECTS": "0"}):
                tree, safe_archive = PAIR["export_commit"](git, repo, first, owned)
            self.assertEqual(tree, first_tree)
            with ZipFile(safe_archive) as archive:
                self.assertEqual(archive.read("mark.txt"), b"committed-A")
                self.assertEqual(archive.read("committed.txt"), b"this file is tracked")
            self.assertEqual(mark.read_bytes(), b"uncommitted-worktree")


if __name__ == "__main__":
    unittest.main()
