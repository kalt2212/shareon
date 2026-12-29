#!/usr/bin/env python3
"""Tests of play_release.py. No credentials and no network: python3 scripts/test_play_release.py"""
import base64
import contextlib
import hashlib
import io
import json
import os
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

import play_release as pr

SHA = "a" * 40
OLD = {"name": "1.3.1", "versionCodes": ["6"], "status": "completed"}
STAGED = {"name": "1.4.0", "versionCodes": ["7"], "status": "inProgress", "userFraction": 0.1, "releaseNotes": [{"language": "es-ES", "text": "x"}]}
HALTED = {**STAGED, "status": "halted"}
CONFIG = "version: 2.1\n"
DRAFT = {"name": "d", "versionCodes": [], "status": "draft"}


class FakeGitHub:
    def __init__(self, head=SHA):
        self.head, self.issues, self.compare = head, [], "ahead"
        self.runs = [self.a_run(i, p) for i, p in enumerate(pr.REQUIRED_WORKFLOWS, 1)]
        self.statuses = [{"context": c, "state": "success"} for c in pr.REQUIRED_STATUSES]

    def a_run(self, id, path, status="completed", conclusion="success", branch="android"):
        return {"id": id, "path": path, "status": status, "conclusion": conclusion, "head_branch": branch, "head_sha": self.head}

    def __call__(self, path):
        if path.startswith("actions/runs"):
            return {"total_count": len(self.runs), "workflow_runs": self.runs}
        if path.startswith("issues"):
            return self.issues
        if path.startswith("compare/"):
            return {"status": self.compare}
        if "/status" in path:
            return {"total_count": len(self.statuses), "statuses": self.statuses}
        if path.startswith("commits/"):
            return {"sha": self.head}
        raise AssertionError(path)


class FakePlay:
    """Stands for http(): keeps one edit and only publishes its tracks on commit."""

    def __init__(self, **tracks):
        self.live = {"internal": [], "production": [OLD], **tracks}
        self.edit, self.calls, self.fail, self.uploaded = None, [], None, "7"
        self.summaries = {"internal": [], "production": []}

    def __call__(self, method, url, body=None, headers=None, timeout=60):
        if url == pr.TOKEN_URL:
            return {"access_token": "t"}
        if "/applications/app.shareon/tracks/" in url:
            assert method == "GET" and body is None and headers == {"Authorization": "Bearer t"}
            path = url.split("/applications/app.shareon", 1)[1]
            self.calls.append(f"GET {path}")
            if self.fail:
                raise pr.ReleaseError("simulado")
            return {"releases": self.summaries[path.split("/")[2]]}
        assert "/applications/app.shareon/edits" in url, url
        path = url.split("/edits", 1)[1]
        self.calls.append(f"{method} {path}")
        if self.fail and self.fail in f"{method} {path}":
            raise pr.ReleaseError("simulado")
        if (method, path) == ("POST", ""):
            self.edit = json.loads(json.dumps(self.live))
            return {"id": "e1"}
        if method == "DELETE":
            self.edit = None
        elif "bundles?" in path:
            assert url.startswith(pr.API + "/upload/"), url
            self.bundle = body
            return {"versionCode": self.uploaded}
        elif path.endswith("/bundles"):
            return {"bundles": [{"versionCode": 6}]}
        elif path.endswith("/tracks"):
            return {"tracks": [{"track": t, "releases": r} for t, r in self.edit.items()]}
        elif method == "PUT":
            data = json.loads(body)
            self.edit[data["track"]] = data["releases"]
        elif ":commit" in path:
            self.live, self.edit = self.edit, None
        return {}


class FakeCircle:
    """Stands for fetch(): one release build of a commit, in the second page of pipelines."""

    def __init__(self, sha=SHA):
        self.sha, self.source, self.calls = sha, CONFIG, []
        self.tag = f"release-build-{sha[:12]}"
        self.workflow = {"id": "w1", "name": "release", "status": "success"}
        self.job = {"name": "release-bundle", "status": "success", "job_number": 5}
        self.host = pr.ARTIFACTS
        self.info = {"commit": sha, "cloud": []}
        self.bundle = self.a_bundle(sha)

    @staticmethod
    def a_bundle(sha):
        out = io.BytesIO()
        with zipfile.ZipFile(out, "w") as z:
            z.writestr("base/root/META-INF/version-control-info.textproto", f'repositories {{\n  system: GIT\n  revision: "{sha}"\n}}\n')
        return out.getvalue()

    def __call__(self, url):
        self.calls.append(url)
        if url == self.host + "aab":
            return self.bundle
        if url == self.host + "json":
            return json.dumps({"sha256": hashlib.sha256(self.bundle).hexdigest(), **self.info}).encode()
        assert url.startswith("https://circleci.com/api/v2/"), url
        path = url.split("/api/v2/")[1]
        project = "project/gh/kalt2212/shareon/"
        other = {"id": "p0", "vcs": {"revision": self.sha, "branch": "android"}}
        return json.dumps({
            project + "pipeline": {"items": [other], "next_page_token": "a/b"},
            project + "pipeline?page-token=a%2Fb": {"items": [{"id": "p1", "vcs": {"revision": self.sha, "tag": self.tag}}], "next_page_token": None},
            "pipeline/p1/config": {"source": self.source},
            "pipeline/p1/workflow": {"items": [self.workflow]},
            "workflow/w1/job": {"items": [self.job]},
            project + "5/artifacts": {"items": [{"path": "release/release.json", "url": self.host + "json"},
                                                {"path": "release/app-release.aab", "url": self.host + "aab"}]},
        }[path]).encode()


class CiTest(unittest.TestCase):
    def setUp(self):
        self.gh = FakeGitHub()

    def refuses(self, text):
        with self.assertRaisesRegex(pr.ReleaseError, text):
            pr.check_ci(SHA, self.gh)

    def test_green(self):
        pr.check_ci(SHA, self.gh)

    def test_failed_running_or_missing_workflow(self):
        self.gh.runs[0]["conclusion"] = "failure"
        self.refuses("ci.yml: failure")
        self.gh.runs[0].update(status="in_progress", conclusion=None)
        self.refuses("ci.yml: in_progress")
        del self.gh.runs[0]
        self.refuses("ci.yml: no se ha ejecutado")

    def test_a_green_run_of_another_branch_does_not_count(self):
        self.gh.runs[0]["head_branch"] = "other"
        self.refuses("ci.yml: no se ha ejecutado")

    def test_only_the_latest_run_of_a_workflow_counts(self):
        self.gh.runs.append(self.gh.a_run(9, pr.REQUIRED_WORKFLOWS[0], conclusion="failure"))
        self.refuses("ci.yml: failure")
        self.gh.runs.append(self.gh.a_run(10, pr.REQUIRED_WORKFLOWS[0]))
        pr.check_ci(SHA, self.gh)

    def test_an_optional_workflow_that_ran_must_be_green(self):
        self.gh.runs.append(self.gh.a_run(9, ".github/workflows/web.yml", conclusion="failure"))
        self.refuses("web.yml: failure")

    def test_emulator_qa(self):
        self.gh.statuses[0]["state"] = "pending"
        self.refuses("qa-android: pending")
        self.gh.statuses.clear()
        self.refuses("qa-android: no se ha ejecutado")

    def test_open_security_gate_issue(self):
        self.gh.issues = [{"number": 1}]
        self.refuses("security-gate")

    def test_truncated_list_is_refused(self):
        gh = self.gh
        with self.assertRaisesRegex(pr.ReleaseError, "demasiadas"):
            pr.check_ci(SHA, lambda p: {"total_count": 101, "workflow_runs": gh.runs} if p.startswith("actions") else gh(p))


class RepoCase(unittest.TestCase):
    """A small git repository with the files the script reads."""

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name).resolve()
        self.repo = self.tmp / "repo"
        (self.repo / "app").mkdir(parents=True)
        (self.repo / "app/build.gradle.kts").write_text('versionCode = 7\nversionName = "1.4.0"\n')
        (self.repo / ".circleci").mkdir()
        (self.repo / ".circleci/config.yml").write_text(CONFIG)
        for lang in ("es-ES", "en-US"):
            (self.repo / "whatsnew" / lang).mkdir(parents=True)
            (self.repo / "whatsnew" / lang / "default.txt").write_text("- Nota.\n")
        (self.repo / ".gitignore").write_text("keystore/\n*/build/\n")
        self.git("init", "-q")
        self.git("add", ".")
        self.git("-c", "user.name=t", "-c", "user.email=t@example.invalid", "-c", "commit.gpgsign=false", "commit", "-qm", "x")
        self.head = self.git("rev-parse", "HEAD").strip()

    def git(self, *args):
        return subprocess.run(["git", *args], cwd=self.repo, check=True, capture_output=True, text=True).stdout


class CommitTest(RepoCase):
    def test_clean_green_head(self):
        self.assertEqual(pr.check_commit(self.repo, FakeGitHub(self.head)), self.head)

    def test_not_the_head_of_android(self):
        with self.assertRaisesRegex(pr.ReleaseError, "no es la cabeza de android"):
            pr.check_commit(self.repo, FakeGitHub(SHA))

    def test_dirty_or_untracked(self):
        self.git("config", "status.showUntrackedFiles", "no")
        (self.repo / "app/New.kt").write_text("")
        with self.assertRaisesRegex(pr.ReleaseError, "sin confirmar"):
            pr.check_commit(self.repo, FakeGitHub(self.head))

    def test_the_clone_ignores_the_git_configuration(self):
        hooks = self.tmp / "hooks"
        hooks.mkdir()
        (hooks / "post-checkout").write_text("#!/bin/sh\ntouch app/Hook.kt\n")
        (hooks / "post-checkout").chmod(0o755)
        config = self.tmp / ".gitconfig"
        config.write_text(f"[core]\n\thooksPath = {hooks}\n")
        with mock.patch.dict(os.environ, {"HOME": str(self.tmp), "GIT_DIR": "/nowhere"}):
            clone = pr.clean_clone(self.repo, self.head, self.tmp)
        self.assertFalse((clone / "app/Hook.kt").exists())
        self.assertTrue((clone / "app/build.gradle.kts").exists())

    def test_red_ci(self):
        gh = FakeGitHub(self.head)
        gh.runs[1]["conclusion"] = "failure"
        with self.assertRaisesRegex(pr.ReleaseError, "no está en verde"):
            pr.check_commit(self.repo, gh)


class BundleTest(unittest.TestCase):
    """What comes from CircleCI is only accepted when everything points to the checked commit."""

    def setUp(self):
        self.circle = FakeCircle()
        patch = mock.patch.object(pr, "fetch", self.circle)
        patch.start()
        self.addCleanup(patch.stop)
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = tmp.name

    def get(self):
        files = pr.find_build(SHA, CONFIG)
        digest, cloud = pr.build_info(SHA, files)
        return cloud, pr.download_bundle(SHA, files, digest, self.tmp).read_bytes()

    def refuses(self, text):
        with self.assertRaisesRegex(pr.ReleaseError, text):
            self.get()

    def test_the_build_of_the_commit(self):
        self.circle.info["cloud"] = ["dropbox", "\x1b[2J"]
        self.assertEqual(self.get(), (["dropbox"], self.circle.bundle))

    def test_no_build_of_this_commit(self):
        self.circle.sha = "b" * 40
        self.refuses("lánzala con «build»")

    def test_only_a_build_of_its_tag_counts(self):
        self.circle.tag = "release-build-other"
        self.refuses("lánzala con «build»")

    def test_failed_or_other_job(self):
        for part, key, bad in (("workflow", "status", "failed"), ("workflow", "status", "running"), ("workflow", "name", "qa"),
                               ("job", "status", "failed"), ("job", "name", "qa-android")):
            good = dict(getattr(self.circle, part))
            with self.subTest(f"{part} {bad}"):
                getattr(self.circle, part)[key] = bad
                self.refuses("lánzala con «build»")
            setattr(self.circle, part, good)

    def test_a_configuration_that_is_not_in_the_commit(self):
        self.circle.source = CONFIG + "jobs: {}\n"
        self.refuses("no compiló con el .circleci/config.yml")

    def test_files_from_another_server_or_expired(self):
        self.circle.host = "https://example.invalid/"
        self.refuses("ya no tiene sus ficheros")

    def test_another_commit_in_the_description(self):
        self.circle.info["commit"] = "b" * 40
        self.refuses("es de otro commit")

    def test_unreadable_description(self):
        for bad in ({"cloud": None}, {"sha256": "x"}):
            with self.subTest(bad):
                self.circle.info = {"commit": SHA, "cloud": [], **bad}
                self.refuses("no se entiende" if "cloud" in bad else "no coincide con el hash")

    def test_the_hash_does_not_match(self):
        self.circle.info["sha256"] = "0" * 64
        self.refuses("no coincide con el hash")

    def test_the_bundle_itself_names_another_commit(self):
        for bundle in (FakeCircle.a_bundle("b" * 40), b"not a zip"):
            self.circle.bundle = bundle
            self.refuses("otro commit|no dice de qué commit")


class LocalFilesTest(RepoCase):
    def keystore(self, text="storeFile=k.jks\nstorePassword=one=1\nkeyAlias=al\nkeyPassword=two\n"):
        folder = self.tmp / "keys"
        folder.mkdir(exist_ok=True)
        (folder / "k.jks").write_text("")
        (folder / "keystore.properties").write_text(text)
        return folder

    def test_signing_from_a_folder_outside_the_clone(self):
        store, env = pr.signing_env(self.keystore(), {})
        self.assertEqual(env, {"SHAREON_KEY_ALIAS": "al", "SHAREON_STORE_PASSWORD": "one=1", "SHAREON_KEY_PASSWORD": "two"})
        self.assertEqual(store, self.tmp / "keys/k.jks")

    def test_variables_win(self):
        _, env = pr.signing_env(self.keystore(), {"SHAREON_KEY_PASSWORD": "v"})
        self.assertEqual(env["SHAREON_KEY_PASSWORD"], "v")

    def test_missing_store_or_password(self):
        with self.assertRaisesRegex(pr.ReleaseError, "almacén"):
            pr.signing_env(self.repo / "keystore", {})
        with self.assertRaisesRegex(pr.ReleaseError, "keyPassword"):
            pr.signing_env(self.keystore("storeFile=k.jks\nstorePassword=hidden\n"), {})

    def test_errors_do_not_show_the_value(self):
        with self.assertRaises(pr.ReleaseError) as e:
            pr.signing_env(self.keystore("storePassword=hid\\den\n"), {})
        self.assertNotIn("den", str(e.exception).replace("barra invertida", ""))

    def test_cloud_accounts(self):
        with self.assertRaisesRegex(pr.ReleaseError, "--without-cloud"):
            pr.check_cloud([], False)
        self.assertEqual(pr.check_cloud([], True), [])
        self.assertEqual(pr.check_cloud(["dropbox"], False), ["dropbox"])

    def test_signature_exit_codes(self):
        # A fake JDK: jarsigner exits with the given code and keytool prints a fingerprint.
        mark = ":".join(["AB"] * 32)
        (self.tmp / "bin").mkdir()
        for code, accepted in ((0, True), (4, True), (6, True), (1, False), (16, False), (20, False)):
            for tool, body in (("jarsigner", f"exit {code}"), ("keytool", f"echo SHA256: {mark}")):
                (self.tmp / "bin" / tool).write_text(f"#!/bin/sh\n{body}\n")
                (self.tmp / "bin" / tool).chmod(0o755)
            with self.subTest(code):
                with contextlib.nullcontext() if accepted else self.assertRaises(pr.ReleaseError):
                    pr.check_signature(self.tmp, self.tmp / "x.aab", {mark})
        with self.assertRaises(pr.ReleaseError):
            pr.check_signature(self.tmp, self.tmp / "x.aab", {"other"})

    def test_long_notes(self):
        (self.repo / "whatsnew/es-ES/default.txt").write_text("x" * 501)
        with self.assertRaisesRegex(pr.ReleaseError, "500"):
            pr.release_notes(self.repo)

    def test_passwords_are_not_arguments_and_the_play_key_does_not_reach_jarsigner(self):
        (self.tmp / "bin").mkdir()
        tool = self.tmp / "bin/jarsigner"
        tool.write_text(f'#!/bin/sh\necho "$@" > "{self.tmp}/args"\nenv > "{self.tmp}/env"\n')
        tool.chmod(0o755)
        signing = {"SHAREON_KEY_ALIAS": "al", "SHAREON_STORE_PASSWORD": "hidden1", "SHAREON_KEY_PASSWORD": "hidden2"}
        with mock.patch.dict(os.environ, {pr.KEY_ENV: "/private/key.json"}):
            pr.sign(self.tmp, self.tmp / "k.jks", signing, self.tmp / "in.aab", self.tmp / "out.aab")
        args, env = (self.tmp / "args").read_text(), (self.tmp / "env").read_text()
        self.assertNotIn("hidden", args)
        self.assertIn("SHAREON_KEY_PASSWORD=hidden2", env)
        self.assertNotIn("/private/key.json", env)


class KeyTest(RepoCase):
    def write(self, text, folder=None, mode=0o600):
        path = (folder or self.tmp) / "k.json"
        path.write_text(text)
        path.chmod(mode)
        return path

    def test_refusals(self):
        with self.assertRaisesRegex(pr.ReleaseError, "dentro del repositorio"):
            pr.load_key(self.write("{}", self.repo), self.repo)
        with self.assertRaisesRegex(pr.ReleaseError, "chmod 600"):
            pr.load_key(self.write("{}", mode=0o644), self.repo)
        with self.assertRaises(pr.ReleaseError) as e:
            pr.load_key(self.write('{"private_key": "hidden"'), self.repo)
        self.assertNotIn("hidden", str(e.exception))

    def test_messages_name_files_without_their_folder(self):
        for f in (lambda: pr.signing_env(self.tmp / "secret", {}), lambda: pr.load_key(self.tmp / "secret/k.json", self.repo)):
            with self.assertRaises(pr.ReleaseError) as e:
                f()
            self.assertNotIn("secret", str(e.exception))

    def test_jwt_signature(self):
        pem, public = self.tmp / "k.pem", self.tmp / "k.pub"
        openssl = "/usr/bin/openssl"
        subprocess.run([openssl, "genrsa", "-out", pem, "2048"], check=True, capture_output=True)
        subprocess.run([openssl, "rsa", "-in", pem, "-pubout", "-out", public], check=True, capture_output=True)
        head, claims, signature = pr.make_jwt({"client_email": "a@example.invalid", "private_key": pem.read_text()}, 1000).split(".")
        decode = lambda s: base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))
        self.assertEqual(json.loads(decode(claims)), {"iss": "a@example.invalid", "scope": pr.SCOPE, "aud": pr.TOKEN_URL, "iat": 1000, "exp": 4600})
        (self.tmp / "sig").write_bytes(decode(signature))
        done = subprocess.run([openssl, "dgst", "-sha256", "-verify", public, "-signature", self.tmp / "sig"],
                              input=f"{head}.{claims}".encode(), capture_output=True)
        self.assertEqual(done.returncode, 0, done.stderr)


class PlanTest(unittest.TestCase):
    def refuses(self, text, f, *args):
        with self.assertRaisesRegex(pr.ReleaseError, text):
            f(*args)

    def test_testing_track_replaces_the_release_and_keeps_drafts(self):
        plan = pr.plan_release("internal", [OLD, DRAFT], 7, "n", [], None)
        self.assertEqual(plan, [{"name": "n", "versionCodes": ["7"], "releaseNotes": [], "status": "completed"}, DRAFT])

    def test_production_is_staged_and_keeps_the_completed_release(self):
        new, *rest = pr.plan_release("production", [HALTED, OLD], 8, "n", [], 5)
        self.assertEqual((new["status"], new["userFraction"], rest), ("inProgress", 0.05, [OLD]))

    def test_production_for_everyone_replaces_the_completed_release_and_keeps_drafts(self):
        plan = pr.plan_release("production", [OLD, DRAFT], 8, "n", [], 100)
        self.assertEqual(plan, [{"name": "n", "versionCodes": ["8"], "releaseNotes": [], "status": "completed"}, DRAFT])
        # Just below 100 it is still staged.
        self.assertEqual(pr.plan_release("production", [OLD], 8, "n", [], 99.99)[0]["status"], "inProgress")

    def test_production_refusals(self):
        self.refuses("--rollout", pr.plan_release, "production", [OLD], 7, "n", [], None)
        self.refuses("en curso", pr.plan_release, "production", [STAGED, OLD], 8, "n", [], 5)
        self.refuses("no es más nueva", pr.plan_release, "production", [OLD], 6, "n", [], 5)
        self.refuses("sobre la que escalonar", pr.plan_release, "production", [], 7, "n", [], 5)
        self.refuses("sobre la que escalonar", pr.plan_release, "production", [DRAFT], 7, "n", [], 100)
        self.refuses("en curso", pr.plan_release, "production", [STAGED, OLD], 8, "n", [], 100)
        self.refuses("no es más nueva", pr.plan_release, "production", [OLD], 6, "n", [], 100)
        self.refuses("solo se usa", pr.plan_release, "internal", [], 7, "n", [], 5)

    def test_expand_and_complete(self):
        self.assertEqual(pr.plan_rollout([STAGED, OLD], 25, False), [{**STAGED, "userFraction": 0.25}, OLD])
        done = pr.plan_rollout([STAGED, OLD], 100, False)
        self.assertEqual([(r["status"], r["versionCodes"], "userFraction" in r) for r in done], [("completed", ["7"], False)])

    def test_expand_refusals(self):
        self.refuses("solo puede subir", pr.plan_rollout, [STAGED, OLD], 5, False)
        self.refuses("solo puede subir", pr.plan_rollout, [STAGED, OLD], 10, False)
        self.refuses("--resume", pr.plan_rollout, [HALTED, OLD], 50, False)
        self.refuses("No hay un despliegue", pr.plan_rollout, [OLD], 50, False)

    def test_halt_and_resume(self):
        self.assertEqual(pr.plan_halt([STAGED, OLD]), [HALTED, OLD])
        self.refuses("ya está detenido", pr.plan_halt, [HALTED, OLD])
        self.assertEqual(pr.plan_rollout([HALTED, OLD], 10, True), [STAGED, OLD])

    def test_rollout_limited_to_some_countries(self):
        limited = {**STAGED, "countryTargeting": {"countries": ["ES"]}}
        self.assertEqual(pr.plan_rollout([limited, OLD], 25, False)[0]["countryTargeting"], {"countries": ["ES"]})
        self.assertEqual(pr.plan_halt([limited, OLD]), [HALTED, OLD])
        self.refuses("Play Console", pr.plan_rollout, [limited, OLD], 100, False)


class CommandTest(RepoCase):
    """Whole commands against a fake GitHub and a fake Google Play."""

    def setUp(self):
        super().setUp()
        self.gh, self.play = FakeGitHub(self.head), FakePlay()
        key = self.tmp / "key.json"
        key.write_text('{"client_email": "a@example.invalid", "private_key": "x"}')
        key.chmod(0o600)
        self.key = str(key)
        check_ci, check_commit, commit_of = pr.check_ci, pr.check_commit, pr.commit_of
        self.circle = FakeCircle(self.head)
        self.sign = mock.Mock(side_effect=self.fake_sign)
        self.signature = mock.Mock()
        patch = mock.patch.object(pr.Edit, "lock_path", self.tmp / "lock")
        patch.start()
        self.addCleanup(patch.stop)
        for name, value in {
            "check_ci": lambda sha, gh=None: check_ci(sha, self.gh),
            "check_commit": lambda repo: check_commit(repo, self.gh),
            "commit_of": lambda release: commit_of(release, self.gh),
            "PlayApi": lambda k, api=pr.PlayApi: api(k, self.play),
            "make_jwt": lambda *_: "jwt", "fetch": self.circle, "sign": self.sign, "check_signature": self.signature,
            "find_java": lambda *_: Path("/jdk"),
            "signing_env": lambda *_: (Path("k"), {"SHAREON_KEY_ALIAS": "al"}), "store_fingerprint": lambda *_: {"F"},
        }.items():
            patch = mock.patch.object(pr, name, value)
            patch.start()
            self.addCleanup(patch.stop)

    @staticmethod
    def fake_sign(java, store, signing, unsigned, signed):
        signed.write_bytes(b"signed " + unsigned.read_bytes())
        return signed

    def main(self, *args):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = pr.main(["--repo", str(self.repo), "--key", self.key, *args])
        return code, out.getvalue() + err.getvalue()

    def nothing_changed(self):
        self.assertFalse([c for c in self.play.calls if ":commit" in c])
        self.assertIsNone(self.play.edit, "the edit was not deleted")

    def test_publish_goes_to_internal_by_default(self):
        code, out = self.main("publish", "--without-cloud")
        self.assertEqual(code, 0, out)
        release = self.play.live["internal"][0]
        self.assertEqual((release["name"], release["versionCodes"], release["status"]), (f"1.4.0 (7) {self.head[:12]}", ["7"], "completed"))
        self.assertLessEqual(len(release["name"]), 50)
        self.assertEqual({n["language"] for n in release["releaseNotes"]}, {"es-ES", "en-US"})
        self.assertEqual(self.play.live["production"], [OLD])
        self.assertIn("POST /e1:validate", self.play.calls)
        self.assertTrue(self.play.calls[-1].endswith("changesInReviewBehavior=ERROR_IF_IN_REVIEW"))

    def test_publish_to_production_is_staged(self):
        code, out = self.main("publish", "--track", "production", "--rollout", "5", "--without-cloud")
        self.assertEqual(code, 0, out)
        self.assertEqual([(r["status"], r.get("userFraction")) for r in self.play.live["production"]], [("inProgress", 0.05), ("completed", None)])

    def test_production_needs_a_percentage_below_100(self):
        self.assertEqual(self.main("publish", "--track", "production")[0], 1)
        for bad in ("100", "99.999999", "10.001", "0", "-1", "nan", "inf", "x"):
            with self.assertRaises(SystemExit):
                self.main("publish", "--track", "production", "--rollout", bad)
        self.assertEqual(self.play.calls, [])

    def test_red_ci_neither_downloads_nor_calls_google(self):
        self.gh.runs[0]["conclusion"] = "failure"
        self.assertEqual(self.main("publish", "--without-cloud")[0], 1)
        self.assertEqual(self.circle.calls, [])
        self.assertEqual(self.play.calls, [])

    def test_android_moves_meanwhile(self):
        def sign(*args):
            self.gh.head = SHA
            return self.fake_sign(*args)
        self.sign.side_effect = sign
        self.assertEqual(self.main("publish", "--without-cloud")[0], 1)
        self.assertFalse([c for c in self.play.calls if "bundles?" in c])
        self.nothing_changed()

    def test_sign_only_does_not_call_google(self):
        self.assertEqual(self.main("publish", "--without-cloud", "--sign-only")[0], 0)
        self.assertEqual(self.play.calls, [])
        self.assertEqual((self.repo / pr.AAB).read_bytes(), b"signed " + self.circle.bundle)

    def test_a_bundle_that_cannot_be_trusted_is_neither_signed_nor_uploaded(self):
        self.circle.info["sha256"] = "0" * 64
        self.assertEqual(self.main("publish", "--without-cloud")[0], 1)
        self.sign.assert_not_called()
        self.nothing_changed()

    def test_no_build_yet(self):
        self.circle.workflow["status"] = "running"
        code, out = self.main("publish", "--without-cloud")
        self.assertEqual(code, 1)
        self.assertIn("lánzala con «build»", out)
        self.assertEqual(self.play.calls, [])

    def test_only_the_files_of_the_commit_count(self):
        # A change hidden from git status: the version, the notes and the configuration come from the commit.
        for name, text in (("app/build.gradle.kts", 'versionCode = 8\nversionName = "9"\n'), (pr.CONFIG, "changed"),
                           ("whatsnew/es-ES/default.txt", "changed")):
            self.git("update-index", "--assume-unchanged", name)
            (self.repo / name).write_text(text)
        self.assertEqual(self.git("status", "--porcelain"), "")
        code, out = self.main("publish", "--without-cloud")
        self.assertEqual(code, 0, out)
        release = self.play.live["internal"][0]
        self.assertEqual(release["versionCodes"], ["7"])
        self.assertNotIn("changed", json.dumps(release))

    def test_a_bundle_without_cloud_accounts_needs_the_option(self):
        self.assertIn("--without-cloud", self.main("publish")[1])
        self.assertEqual(self.play.calls, [])
        self.circle.info["cloud"] = ["box"]
        code, out = self.main("publish")
        self.assertEqual(code, 0, out)
        self.assertIn("Cuentas en la nube: box", out)

    def test_build_tags_only_a_green_head(self):
        with mock.patch.object(pr, "run", wraps=pr.run) as run:
            run.side_effect = lambda args, **kw: "" if args[0] == "gh" else mock.DEFAULT
            self.assertEqual(self.main("build")[0], 0)
            tag = [c.args[0] for c in run.call_args_list if c.args[0][0] == "gh"]
            self.assertEqual(len(tag), 1)
            self.assertEqual([a for a in tag[0] if "=" in a], [f"ref=refs/tags/release-build-{self.head[:12]}", f"sha={self.head}"])
            run.reset_mock()
            self.gh.runs[0]["conclusion"] = "failure"
            self.assertEqual(self.main("build")[0], 1)
            self.assertFalse([c for c in run.call_args_list if c.args[0][0] == "gh"])

    def test_a_bad_signature_stops_everything(self):
        self.signature.side_effect = pr.ReleaseError("firma")
        self.assertEqual(self.main("publish", "--without-cloud")[0], 1)
        self.assertFalse([c for c in self.play.calls if "bundles?" in c])
        self.nothing_changed()
        self.assertEqual(self.main("publish", "--without-cloud", "--sign-only")[0], 1)
        self.assertFalse((self.repo / pr.AAB).exists())

    def test_the_uploaded_bundle_is_the_checked_one(self):
        self.main("publish", "--without-cloud")
        (_, aab, expected), _ = self.signature.call_args
        self.assertEqual((aab.name, expected), ("app-release.aab", {"F"}))
        self.assertEqual(self.play.bundle, b"signed " + self.circle.bundle)

    def test_no_path_of_the_mac_is_printed(self):
        home = {"HOME": str(self.tmp)}  # everything in this test hangs from the home folder
        missing = ["--keystore-dir", str(self.tmp / "none"), "--key", str(self.tmp / "none.json")]
        with mock.patch.dict(os.environ, home):
            outputs = [self.main("publish", "--without-cloud"), self.main("publish", "--without-cloud", "--sign-only"),
                       self.main("check"), self.main(*missing, "check"), self.main(*missing, "status")]
            Path(self.key).chmod(0o644)
            outputs.append(self.main("status"))
            with mock.patch.object(pr, "load_key", side_effect=PermissionError(13, "denied", self.key)):
                outputs.append(self.main("status"))
        for _, out in outputs:
            self.assertNotIn(str(self.tmp), out)

    def test_version_already_in_play(self):
        self.play.live["internal"] = [STAGED]
        code, out = self.main("publish", "--without-cloud")
        self.assertEqual(code, 1)
        self.assertIn("promote", out)
        self.sign.assert_not_called()

    def test_failures_delete_the_edit(self):
        for fail in ("bundles?", "PUT", ":validate"):
            with self.subTest(fail):
                self.play.fail = fail
                self.assertEqual(self.main("publish", "--without-cloud")[0], 1)
                self.assertEqual(self.play.calls[-1], "DELETE /e1")
                self.nothing_changed()

    def test_play_reads_another_version(self):
        self.play.uploaded = "9"
        self.assertEqual(self.main("publish", "--without-cloud")[0], 1)
        self.nothing_changed()

    def test_failed_commit_asks_to_look_first(self):
        self.play.fail = ":commit"
        code, out = self.main("publish", "--without-cloud")
        self.assertEqual(code, 1)
        self.assertIn("status", out)

    def test_promote(self):
        self.main("publish", "--without-cloud")
        code, out = self.main("promote", "--track", "production", "--rollout", "10")
        self.assertEqual(code, 0, out)
        self.assertEqual([r["versionCodes"] for r in self.play.live["production"]], [["7"], ["6"]])
        self.assertEqual(self.play.live["production"][0]["userFraction"], 0.1)

    def test_promote_checks_the_commit(self):
        self.play.live["internal"] = [{**OLD, "versionCodes": ["7"]}]
        self.assertIn("no la subió este script", self.main("promote", "--track", "production", "--rollout", "10")[1])
        self.play.live["internal"][0]["name"] = f"1.4.0 (7) {self.head[:12]}"
        self.gh.compare = "diverged"
        self.assertIn("no está en android", self.main("promote", "--track", "production", "--rollout", "10")[1])
        self.gh.compare = "ahead"
        self.gh.runs[0]["conclusion"] = "failure"
        self.assertIn("no está en verde", self.main("promote", "--track", "production", "--rollout", "10")[1])
        self.nothing_changed()

    def test_rollout_and_halt(self):
        self.play.live["production"] = [STAGED, OLD]
        self.assertEqual(self.main("rollout", "50")[0], 0)
        self.assertEqual(self.main("halt")[0], 0)
        self.assertEqual([(r["status"], r.get("userFraction")) for r in self.play.live["production"]], [("halted", 0.5), ("completed", None)])
        self.assertEqual(self.main("rollout", "50")[0], 1)
        self.assertEqual(self.main("rollout", "100", "--resume")[0], 0)
        self.assertEqual([r["status"] for r in self.play.live["production"]], ["completed"])

    def test_failed_halt_points_to_play_console(self):
        self.play.live["production"] = [STAGED, OLD]
        self.play.fail = ":commit"
        code, out = self.main("halt")
        self.assertEqual(code, 1)
        self.assertIn("detenlo ahora desde Play Console", out)

    def test_only_one_run_at_a_time(self):
        with pr.Edit(pr.PlayApi({})):
            code, out = self.main("status")
        self.assertEqual(code, 1)
        self.assertIn("espera a que termine", out)
        self.assertEqual(self.main("status")[0], 0)

    def test_status_deletes_its_edit(self):
        code, out = self.main("status")
        self.assertEqual(code, 0)
        self.assertIn("completed  6  1.3.1", out)
        self.assertEqual(self.play.calls, ["POST ", "GET /e1/tracks", "DELETE /e1"])


    def test_automatic_promotion_is_locked_to_the_approved_candidate(self):
        release = {**OLD, "name": f"1.5.0 (8) {self.head[:12]}", "versionCodes": ["8"]}
        self.play.live["internal"] = [release]
        summary = {"track": "internal", "activeArtifacts": [{"versionCode": 8}],
                   "releaseLifecycleState": "RELEASE_LIFECYCLE_STATE_PUBLISHED"}
        self.play.summaries["internal"] = [summary]
        base = ("promote", "--track", "production", "--rollout", "100")
        def promote(commit=self.head, code="8"):
            return self.main(*base, "--expected-commit", commit, "--expected-version-code", code)
        for commit, code in (("0" * 40, "8"), (self.head, "9"), (self.head, "7")):
            self.assertEqual(promote(commit, code)[0], 1)
            self.nothing_changed()
        for busy in (HALTED, STAGED, DRAFT):
            self.play.live["production"] = [busy, OLD]
            code, out = promote()
            self.assertEqual(code, 1)
            self.assertIn("no se modifica", out)
            self.nothing_changed()
        self.play.live["production"] = [OLD]
        self.play.summaries["internal"] = [{**summary, "releaseLifecycleState": "RELEASE_LIFECYCLE_STATE_IN_REVIEW"}]
        self.assertEqual(promote()[0], 1)
        self.nothing_changed()
        self.play.summaries["internal"] = [summary]
        code, out = promote()
        self.assertEqual(code, 0, out)
        self.assertIn("al 100 %", out)
        self.assertEqual([(r["status"], r["versionCodes"], "userFraction" in r) for r in self.play.live["production"]],
                         [("completed", ["8"], False)])
        self.assertFalse(any("bundles?" in call for call in self.play.calls))

    def test_automatic_promotion_refuses_other_arguments_before_calling_google(self):
        good = {"--from": "internal", "--track": "production", "--rollout": "100",
                "--expected-commit": self.head, "--expected-version-code": "8"}
        for change in ({"--rollout": "20"}, {"--rollout": "99.99"}, {"--from": "alpha"}, {"--track": "beta"},
                       {"--expected-commit": None}, {"--expected-version-code": None},
                       {"--expected-commit": self.head[:12]}, {"--expected-commit": self.head + "0"},
                       {"--expected-commit": "A" * 40}, {"--expected-commit": ""},
                       {"--expected-version-code": "7"}, {"--expected-version-code": "0"},
                       {"--expected-version-code": "2100000001"}):
            options = [x for k, v in {**good, **change}.items() if v is not None for x in (k, v)]
            args = pr.parser().parse_args(["--repo", str(self.repo), "--key", self.key, "promote", *options])
            # Straight to the command: main() has its own check of --track and --rollout.
            with self.subTest(change), self.assertRaisesRegex(pr.ReleaseError, "promoción automática requiere"):
                pr.cmd_promote(args)
        self.assertEqual(self.play.calls, [])

    def test_everyone_at_once_needs_the_approved_candidate(self):
        self.play.live["internal"] = [{**OLD, "name": f"1.5.0 (8) {self.head[:12]}", "versionCodes": ["8"]}]
        code, out = self.main("promote", "--track", "production", "--rollout", "100")
        self.assertEqual(code, 1)
        self.assertIn("exige --expected-commit", out)
        self.assertEqual(self.play.calls, [])

    def test_review_status_reports_published_without_an_edit(self):
        self.play.summaries["production"] = [{"track": "production", "activeArtifacts": [{"versionCode": c}],
            "releaseLifecycleState": "RELEASE_LIFECYCLE_STATE_PUBLISHED"} for c in (6, 7)]
        code, out = self.main("review-status", "--track", "production", "--version-code", "7", "--require-published")
        self.assertEqual((code, out.strip()), (0, "production  7  PUBLISHED"))
        self.assertEqual(self.play.calls, ["GET /tracks/production/releases"])
        self.assertIsNone(self.play.edit)

    def test_review_status_fails_closed_for_pending_or_ambiguous_release(self):
        candidate = {"track": "internal", "activeArtifacts": [{"versionCode": 7}],
                     "releaseLifecycleState": "RELEASE_LIFECYCLE_STATE_IN_REVIEW"}
        base = ("review-status", "--track", "internal", "--version-code", "7")
        self.play.summaries["internal"] = [candidate]
        self.assertEqual(self.main(*base), (0, "internal  7  IN_REVIEW\n"))
        for summaries in ([candidate], [], [candidate, candidate], [{**candidate, "track": "production"}],
                          [{**candidate, "activeArtifacts": [{"versionCode": "7"}]}],
                          [{**candidate, "releaseLifecycleState": "UNKNOWN"}]):
            self.play.summaries["internal"] = summaries
            code, out = self.main(*base, "--require-published")
            self.assertEqual(code, 1, out)
            self.assertNotIn("  PUBLISHED", out)
        self.play.fail = True
        self.assertEqual(self.main(*base)[0], 1)
        self.assertEqual(set(self.play.calls), {"GET /tracks/internal/releases"})


if __name__ == "__main__":
    unittest.main()
