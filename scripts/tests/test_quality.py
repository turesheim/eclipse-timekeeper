"""Exercise routing, source identity and real Git change detection in isolation."""
from contextlib import redirect_stdout, redirect_stderr
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import quality


class RepositoryTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.git("init", "-q")
        self.git("config", "user.email", "fixture@example.invalid")
        self.git("config", "user.name", "Quality fixture")
        self.write(".gitignore", "target/\n")
        self.write("README.md", "Fixture\n")
        self.git("add", ".")
        self.git("commit", "-qm", "Fixture")

    def git(self, *args):
        return quality.git(self.root, *args)

    def write(self, name, text):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)


class RoutingTest(unittest.TestCase):
    def test_minimum_groups_and_conservative_unknown_paths(self):
        for paths, expected in [
            (["docs/example.md"], ["quick"]),
            (["server/web/src/theme.js"], ["quick", "web"]),
            ([".agents/skills/dagsverk-change/SKILL.md"], ["quick", "tooling"]),
            ([".codex/hooks.json"], ["quick", "tooling"]),
            (["server/app/pom.xml"], ["quick", "contract", "server"]),
            (["common/timekeeper-domain/Record.java"], ["quick", "contract", "web", "server", "eclipse"]),
            (["new-product/source"], ["quick", "contract", "web", "server", "eclipse"]),
        ]:
            with self.subTest(paths=paths):
                self.assertEqual(quality.select_checks(paths), expected)
        self.assertEqual(quality.select_checks(["common/Record.java"], "quick"), ["quick"])


class BuilderSetupTest(unittest.TestCase):
    @unittest.skipUnless(sys.platform.startswith("linux") and shutil.which("ssh-keygen"), "Needs OpenSSH")
    def test_setup_reuses_the_key_and_never_replaces_an_incomplete_pair(self):
        setup = Path(quality.__file__).with_name("setup_linux_builder.sh")
        with tempfile.TemporaryDirectory() as directory:
            def run_setup():
                return subprocess.run([setup, "--key"], text=True, capture_output=True,
                                      env={**os.environ, "HOME": directory}, stdin=subprocess.DEVNULL)

            key = Path(directory) / ".ssh/dagsverk_build"
            public = key.with_suffix(".pub")
            first = run_setup()
            self.assertEqual(first.returncode, 0, first.stderr)
            self.assertEqual(first.stdout, "restrict " + public.read_text())
            self.assertEqual(key.stat().st_mode & 0o077, 0)
            original = key.stat().st_ino
            self.assertEqual(run_setup().stdout, first.stdout)
            public.unlink()
            self.assertNotEqual(run_setup().returncode, 0)
            self.assertEqual(key.stat().st_ino, original)
            self.assertFalse(public.exists())


@unittest.skipUnless(sys.platform.startswith("linux"), "The remote build client uses Bash")
class RemotePreflightTest(RepositoryTest):
    def setUp(self):
        super().setUp()
        # Route a real two-ref push into a disposable bare repository. Neither
        # Git nor the simulated SSH session can contact a configured builder.
        self.git("init", "--bare", "-q", "target/builder.git")
        self.git("config", f"url.{self.root}/target/builder.git.insteadOf", "dagsverk-build:dagsverk.git")
        for name in ("quality.py", "ci_changes.py", "ci_browser.py"):
            self.write("scripts/" + name, Path(quality.__file__).with_name(name).read_text())
        self.write("scripts/tests/test_docs.py",
                   "import unittest\nfrom pathlib import Path\n"
                   "class DocsTest(unittest.TestCase):\n"
                   "    def test_branch(self):\n"
                   "        self.assertEqual(Path('README.md').read_text().strip(), 'Committed change')\n")
        self.git("add", ".")
        self.git("commit", "-qm", "Quality tools")
        self.git("branch", "parent")
        self.write("README.md", "Committed change\n")
        self.git("commit", "-qam", "Branch")

    def preflight(self, ssh):
        tools = self.root / "target/bin"
        for command, body in (("ssh", ssh), ("rsync", "exit 1")):
            self.write("target/bin/" + command, "#!/bin/sh\ntouch target/attempted\n" + body + "\n")
            (tools / command).chmod(0o700)
        runner = Path(quality.__file__).with_name("remote_preflight.sh")
        return subprocess.run([runner, "parent"], cwd=self.root, text=True, capture_output=True, timeout=30,
                              env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1",
                                   "PATH": str(tools) + os.pathsep + os.environ["PATH"]})

    def test_rejects_unsent_edits_before_contacting_the_builder(self):
        self.write("private.md", "Uncommitted work\n")
        result = self.preflight("exit 255")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Commit your changes", result.stderr)
        self.assertFalse((self.root / "target/attempted").exists())

    def test_unreachable_builder_runs_both_checks_locally_against_the_parent(self):
        result = self.preflight("exit 255")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("locally", result.stderr)
        for mode in ("affected", "pre-pr"):
            receipt = json.loads((self.root / f"target/agent-quality/{mode}.json").read_text())
            self.assertTrue(receipt["passed"])
            self.assertEqual(receipt["base"], self.git("rev-parse", "parent").decode().strip())

    def test_failed_remote_check_is_not_retried_locally(self):
        result = self.preflight('case "$*" in *--is-bare-repository*) exit 0;; esac\necho "Failed on builder"\nexit 1')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Failed on builder", result.stdout)
        self.assertFalse((self.root / "target/agent-quality").exists())

    def test_builder_result_only_satisfies_covered_checks_for_the_same_checkout(self):
        report = self.root / "target/preflight-fixture/affected.json"
        quality.write_json(report, {"fingerprint": quality.fingerprint(self.root), "passed": True,
                                    "mode": "affected", "checks": ["quick", "server"]})
        reference = quality.receipt_path(self.root, "builder-affected")
        reference.parent.mkdir(parents=True)
        reference.symlink_to(report)
        self.assertTrue(quality.verified(self.root, ["server"]))
        self.assertFalse(quality.verified(self.root, ["web"]))
        self.assertFalse(quality.reusable_checks(self.root))
        self.write("README.md", "New work\n")
        self.assertFalse(quality.verified(self.root, ["server"]))


class GitStateTest(RepositoryTest):
    def test_pre_pr_plan_includes_committed_server_changes_without_desktop_matrix(self):
        base = self.git("rev-parse", "HEAD").decode().strip()
        self.write("server/app/pom.xml", "<project/>")
        self.git("add", ".")
        self.git("commit", "-qm", "Change server build")
        with patch.object(quality, "ROOT", self.root), redirect_stdout(io.StringIO()) as output:
            self.assertEqual(quality.main(["--pre-pr", "--base", base, "--plan"]), 0)
        plan = output.getvalue()
        self.assertIn("Desktop CI matrix: skipped", plan)
        self.assertIn("server: ", plan)
        self.assertIn("instance-restore: ", plan)
        self.assertIn("browser-1/", plan)
        self.assertNotIn("\neclipse:", plan)

    def test_pre_pr_excludes_shared_changes_already_landed_on_target(self):
        base = self.git("rev-parse", "HEAD").decode().strip()
        self.write("common/api/openapi.json", "{}")
        self.git("add", ".")
        self.git("commit", "-qm", "Shared contract")
        self.git("branch", "feature")
        self.git("commit", "--amend", "-qm", "Squashed contract")
        target = self.git("rev-parse", "HEAD").decode().strip()
        self.git("switch", "feature")
        self.write("server/app/pom.xml", "<project/>")
        self.git("add", ".")
        self.git("commit", "-qm", "Server build")
        self.assertEqual(quality.pre_pr_paths(self.root, target, base), ["server/app/pom.xml"])

    def test_web_only_pre_pr_builds_fixture_and_runs_selected_browser_specs(self):
        checks, jobs = quality.pre_pr_commands(self.root, ["server/web/src/today.js"])
        self.assertFalse(jobs["eclipse"])
        self.assertNotIn("server", checks)
        self.assertIn("-DskipTests", checks["server-fixture"])
        self.assertIn("app", checks["server-fixture"])
        self.assertNotIn("connect-distribution", checks)
        self.assertIn("today.spec.js", checks["browser-1/1"])

    def test_endpoint_preflight_always_builds_fresh_package_and_tests_http(self):
        paths = ["server/app/src/main/java/net/CalendarResource.java"]
        checks, _ = quality.pre_pr_commands(self.root, paths)
        self.assertIn("verify", checks["server"])
        self.assertNotIn("instance-restore", checks)
        checks, _ = quality.pre_pr_commands(self.root, paths, reused={"server"})
        self.assertNotIn("server", checks)
        self.assertIn("clean", checks["server-fixture"])
        self.assertIn("server-distribution", checks)
        self.assertIn("server-http", checks)
        self.assertIn("calendar.spec.js", checks["browser-1/1"])

    def test_reused_full_server_run_recreates_packaged_restore_classpath(self):
        checks, _ = quality.pre_pr_commands(self.root, ["server/app/pom.xml"], reused={"server"})
        self.assertIn("instance-restore", checks)
        self.assertNotIn("server", checks)
        self.assertNotIn("-DskipTests", checks["server-fixture"])
        self.assertIn("-Dtest=InstanceRestoreRecoveryTest", checks["server-fixture"])

    def test_rig_uses_tooling_and_keeps_product_checks_when_mixed(self):
        rig = ["scripts/remarkable/FigureProbe.java", "scripts/tests/test_remarkable_cloud_rig.py"]
        self.assertEqual(quality.select_checks(rig), ["quick", "tooling"])
        checks, _ = quality.pre_pr_commands(self.root, rig)
        self.assertEqual(list(checks), ["tooling"])
        checks, _ = quality.pre_pr_commands(self.root, rig + ["server/app/src/main/java/net/RemarkableMarkup.java"])
        self.assertIn("server", checks)
        self.assertIn("server-http", checks)
        self.assertIn("remarkable.spec.js", checks["browser-1/1"])

    def test_server_timeout_only_applies_to_verification_and_a_timeout_is_not_reused(self):
        self.write("server/app/pom.xml", "<project/>")
        commands = quality.commands(self.root)
        limits = {}
        run = subprocess.run

        def execute(command, **options):
            for group in ("contract", "server"):
                if command == commands[group]:
                    limits[group] = options["timeout"]
                    if group == "server":
                        raise subprocess.TimeoutExpired(command, options["timeout"])
                    return subprocess.CompletedProcess(command, 0)
            return run(command, **options)

        with patch.object(quality, "ROOT", self.root), patch.object(subprocess, "run", side_effect=execute), \
                redirect_stdout(io.StringIO()), redirect_stderr(io.StringIO()):
            self.assertEqual(quality.main(["--affected", "--server-timeout", "7200"]), 1)
            self.assertEqual(limits, {"contract": 1800, "server": 7200})
            self.assertFalse(quality.reusable_checks(self.root))
            with self.assertRaises(SystemExit):
                quality.main(["--server-timeout", "0"])

    def test_notebook_verification_builds_app_and_cannot_replace_full_server_checks(self):
        paths = ["server/app/src/main/java/net/resheim/timekeeper/server/RemarkableMarkup.java"]
        focused = "server-remarkable"
        self.assertEqual(quality.select_checks(paths), ["quick", "contract", focused])
        checks, _ = quality.pre_pr_commands(self.root, paths)
        self.assertIn("-Premarkable-tests", checks[focused])
        self.assertIn("app", checks[focused])
        self.assertIn("-am", checks[focused])
        self.assertIn("server-http", checks)
        self.assertNotIn("connect-distribution", checks)
        self.assertIn("remarkable.spec.js", checks["browser-1/1"])
        reused, _ = quality.pre_pr_commands(self.root, paths, reused={focused})
        self.assertNotIn(focused, reused)
        self.assertIn("app", reused["server-fixture"])
        for full, extra in ((True, []), (False, ["server/app/pom.xml"])):
            checks, _ = quality.pre_pr_commands(self.root, paths + extra, full, reused={focused})
            self.assertIn("server", checks)
            self.assertNotIn("-pl", checks["server"])
            self.assertIn("connect-distribution", checks)
        receipt = quality.receipt_path(self.root, "affected")
        def record(check):
            quality.write_json(receipt, {"passed": True, "fingerprint": quality.fingerprint(self.root),
                                         "checks": [check]})
        record(focused)
        self.assertFalse(quality.verified(self.root, ["server"]))
        record("server")
        self.assertTrue(quality.verified(self.root, [focused]))

    def test_affected_results_survive_commit_but_not_source_command_or_environment_changes(self):
        base = self.git("rev-parse", "HEAD").decode().strip()
        self.write("server/web/tests/example.py", "pass\n")
        commands = quality.commands(self.root)
        commands["web"] = [sys.executable, "-c", "pass"]
        with patch.object(quality, "ROOT", self.root), patch.object(quality, "commands", return_value=commands), redirect_stdout(io.StringIO()) as output:
            self.assertEqual(quality.main(["--affected"]), 0)
            self.git("add", ".")
            self.git("commit", "-qm", "Web change")
            self.assertEqual(quality.main(["--pre-pr", "--base", base, "--plan"]), 0)
            self.assertIn("Reusing successful affected checks: web", output.getvalue())
            self.assertNotIn("\nweb: ", output.getvalue())
            self.assertIn("server-fixture:", output.getvalue())
            with redirect_stdout(io.StringIO()) as full:
                self.assertEqual(quality.main(["--pre-pr", "--ci-full", "--base", base, "--plan"]), 0)
                self.assertIn("\nweb: ", full.getvalue())
            with patch.dict(quality.os.environ, {"NODE_OPTIONS": "--no-warnings"}):
                self.assertFalse(quality.reusable_checks(self.root))
            with patch.object(quality.time, "time", return_value=quality.time.time() + 86401):
                self.assertFalse(quality.reusable_checks(self.root))
            with patch.dict(commands, {"web": ["npm", "test"]}):
                self.assertFalse(quality.reusable_checks(self.root))
            self.write("README.md", "Other edits\n")
            self.assertFalse(quality.reusable_checks(self.root))

    def test_document_links_ignore_code_and_check_relative_targets(self):
        self.write("docs/guide.md", "[Readme](../README.md#intro) [missing](other.md)\n"
                   "`[inline](example.png)`\n```md\n[example](image.png)\n```\n")
        errors = quality.quick_check(self.root, ["docs/guide.md"])
        self.assertEqual(len(errors), 1)
        self.assertIn("other.md", errors[0])
        self.write("docs/other.md", "Guide\n")
        self.assertEqual([], quality.quick_check(self.root, ["docs/guide.md"]))

    def test_staged_unstaged_untracked_and_deleted_paths(self):
        self.write("staged.py", "x = 1\n")
        self.git("add", "staged.py")
        self.write("README.md", "Changed\n")
        self.write("untracked file.json", "{}\n")
        self.write("target/ignored.json", "{}")
        self.assertEqual(quality.changed_paths(self.root), ["README.md", "staged.py", "untracked file.json"])
        (self.root / "README.md").unlink()
        self.assertIn("README.md", quality.changed_paths(self.root))

    def test_baseline_preserves_existing_changes_but_detects_later_edits(self):
        self.write("README.md", "Existing user edit\n")
        self.write("existing.json", "{}\n")
        baseline = quality.snapshot(self.root)
        self.assertEqual(quality.session_changes(self.root, baseline), [])
        self.write("existing.json", '{"edited":true}\n')
        self.write("new.py", "x = 1\n")
        self.assertEqual(quality.session_changes(self.root, baseline), ["existing.json", "new.py"])

    def test_staged_content_is_detected_when_worktree_has_been_restored(self):
        self.write("README.md", "Staged change\n")
        self.git("add", "README.md")
        self.write("README.md", "Fixture\n")
        self.assertEqual(quality.changed_paths(self.root), ["README.md"])
        before = quality.fingerprint(self.root)
        self.git("reset", "-q", "HEAD", "README.md")
        self.assertNotEqual(quality.fingerprint(self.root), before)

    def test_explicit_path_scope_cannot_escape_repository(self):
        with patch.object(quality, "ROOT", self.root), redirect_stderr(io.StringIO()):
            self.assertEqual(quality.main(["--paths", "../outside.py", "--plan"]), 1)

    def test_explicit_scope_selects_task_checks_without_unrelated_components(self):
        self.write("unrelated/source.java", "class Example {}\n")
        self.write("server/web/tests/example.py", "pass\n")
        output = io.StringIO()
        with patch.object(quality, "ROOT", self.root), redirect_stdout(output):
            self.assertEqual(quality.main(["--paths", "server/web/src/example.js", "--plan"]), 0)
        self.assertIn("quick, web", output.getvalue())
        self.assertNotIn("Checking eclipse", output.getvalue())

    def test_committed_changes_are_detected_after_session_start(self):
        baseline = quality.snapshot(self.root)
        self.write("README.md", "New commit\n")
        self.git("add", ".")
        self.git("commit", "-qm", "During session")
        self.assertEqual(quality.session_changes(self.root, baseline), ["README.md"])
        self.assertEqual(quality.changed_paths(self.root, baseline["head"]), ["README.md"])

    def test_receipt_expires_after_edit_and_cannot_cover_unexecuted_groups(self):
        receipt = {"fingerprint": quality.fingerprint(self.root), "passed": True, "checks": ["quick", "web"]}
        quality.write_json(quality.receipt_path(self.root, "affected"), receipt)
        self.assertTrue(quality.verified(self.root, ["web"]))
        self.assertFalse(quality.verified(self.root, ["server"]))
        self.write("new.py", "x = 1\n")
        self.assertFalse(quality.verified(self.root, ["web"]))

    def test_quick_checks_invalid_source_and_limits_diff_to_selected_files(self):
        self.write("README.md", "Pre-existing trailing whitespace  \n")
        self.write("invalid.py", "def broken(\n")
        self.write("invalid.json", "{")
        errors = quality.quick_check(self.root, ["invalid.py", "invalid.json"])
        self.assertEqual(len(errors), 2)
        self.assertTrue(any("invalid.py" in error for error in errors))
        self.assertTrue(any("invalid.json" in error for error in errors))
        self.write("valid.py", "x = 1\n")
        self.assertEqual(quality.quick_check(self.root, ["valid.py"]), [])

    def test_cli_records_success_and_failure_and_rejects_edits_during_validation(self):
        self.write("server/web/tests/example.py", "pass\n")
        with patch.object(quality, "ROOT", self.root), redirect_stdout(io.StringIO()), redirect_stderr(io.StringIO()):
            for body, expected in [("pass", 0), ("raise SystemExit(7)", 1),
                                   ("from pathlib import Path; Path('README.md').write_text('Changed during check')", 1)]:
                with self.subTest(body=body), patch.object(quality, "commands", return_value={"web": [sys.executable, "-c", body]}):
                    self.assertEqual(quality.main(["--affected"]), expected)
                    receipt = json.loads(quality.receipt_path(self.root, "affected").read_text())
                    self.assertEqual(receipt["passed"], expected == 0)


if __name__ == "__main__":
    unittest.main()
