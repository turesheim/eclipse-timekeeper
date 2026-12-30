#!/usr/bin/env python3
"""Run Dagsverk's shared local/CI checks and record results for the current source."""
import argparse
import ast
import hashlib
import json
import os
from pathlib import Path
from urllib.parse import unquote, urlsplit
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
import tomllib
import xml.etree.ElementTree as ET

from ci_changes import agent_tooling, jobs_for_paths, notebook_only, product_paths, validation_jobs

ROOT = Path(__file__).resolve().parents[1]
CHECK_TIMEOUT = 1800
SERVER_CHECKS = {"server", "server-remarkable"}


def git(root, *args):
    return subprocess.run(["git", *args], cwd=root, capture_output=True, check=True).stdout


def changed_paths(root, base="HEAD"):
    tracked = git(root, "diff", "--no-renames", "--name-only", "-z", base)
    staged = git(root, "diff", "--cached", "--no-renames", "--name-only", "-z", base)
    untracked = git(root, "ls-files", "--others", "--exclude-standard", "-z")
    return sorted(set(os.fsdecode(p) for p in (tracked + staged + untracked).split(b"\0") if p))


def pre_pr_paths(root, target, base):
    # Match GitHub's effective merge diff even when the target already contains
    # some branch changes under different commit IDs. On conflicts, broaden the
    # plan to all paths changed since the merge base.
    merge = subprocess.run(["git", "merge-tree", "--write-tree", target, "HEAD"],
                           cwd=root, capture_output=True)
    if merge.returncode:
        return changed_paths(root, base)
    tree = merge.stdout.decode().strip()
    committed = git(root, "diff", "--no-renames", "--name-only", "-z", target, tree)
    return sorted(set(changed_paths(root)) |
                  {os.fsdecode(path) for path in committed.split(b"\0") if path})


def file_digest(root, name):
    path = root / name
    if path.is_symlink():
        return "symlink:" + os.readlink(path)
    if not path.is_file():
        return "missing"
    return hashlib.sha256(path.read_bytes()).hexdigest() + ":" + oct(path.stat().st_mode & 0o777)


def snapshot(root):
    index = {}
    for entry in git(root, "ls-files", "--stage", "-z").split(b"\0"):
        if entry:
            metadata, name = entry.split(b"\t", 1)
            index.setdefault(os.fsdecode(name), []).append(metadata.decode())
    return {"head": git(root, "rev-parse", "HEAD").decode().strip(),
            "files": {name: [file_digest(root, name), index.get(name)] for name in changed_paths(root)}}


def fingerprint(root):
    return hashlib.sha256(json.dumps(snapshot(root), sort_keys=True).encode()).hexdigest()


def session_changes(root, baseline):
    current = snapshot(root)
    if current["head"] != baseline["head"]:
        names = set(current["files"]) | set(baseline["files"])
        names.update(os.fsdecode(p) for p in git(root, "diff", "--no-renames", "--name-only", "-z",
                                              baseline["head"], "HEAD").split(b"\0") if p)
        return sorted(names)
    # A file absent from the baseline dirty set was clean at session start.
    names = set(current["files"]) | set(baseline["files"])
    return sorted(name for name in names if current["files"].get(name) != baseline["files"].get(name))


def commands(root):
    maven = "mvnw.cmd" if os.name == "nt" else "./mvnw"
    npm = "npm.cmd" if os.name == "nt" else "npm"
    reactor = [maven, "-B", "-ntp", "-f", "server/pom.xml"]
    return {
        "tooling": [sys.executable, "-m", "unittest", "discover", "-s", "scripts/tests", "-v"],
        "contract": [sys.executable, "-m", "unittest", "discover", "-s", "common/api/tests", "-v"],
        "web": [npm, "test", "--prefix", "server/web"],
        "server": [*reactor, "verify"],
        "server-remarkable": [*reactor, "-pl", "app", "-am", "-Premarkable-tests", "verify"],
        "eclipse": [maven, "-B", "-ntp", "verify"],
    }


def select_checks(paths, mode="affected"):
    if mode == "quick":
        return ["quick"]
    if mode == "full":
        return ["quick", "tooling", "contract", "web", "server", "eclipse"]
    checks = {"quick"}
    if any(agent_tooling(p) or p.startswith(("scripts/", ".github/")) for p in paths):
        checks.add("tooling")
    product = product_paths(paths)
    jobs = validation_jobs(paths)
    if jobs["code"]:
        if any(p.startswith("server/web/") for p in product):
            checks.add("web")
        if any(p.startswith("common/") or not p.startswith(("server/", "scripts/", ".github/")) for p in product):
            checks.update(("contract", "web", "server"))
        if any(p.startswith("server/") and not p.startswith("server/web/") for p in product):
            checks.update(("server-remarkable" if notebook_only(product) else "server", "contract"))
        if jobs["eclipse"]:
            checks.add("eclipse")
    return [c for c in ("quick", "tooling", "contract", "web", "server", "server-remarkable", "eclipse") if c in checks]


def eclipse_command(maven, *options):
    command = [maven, "-B", "-ntp", "clean", "verify", "-Dtycho.localArtifacts=ignore", *options]
    if sys.platform.startswith("linux") and not os.environ.get("DISPLAY") and shutil.which("xvfb-run"):
        return ["xvfb-run", "--auto-servernum", "--server-args=-screen 0 1280x900x24", *command]
    return command


def server_group(jobs):
    return "server-remarkable" if jobs["remarkable_tests"] else "server"


def pre_pr_commands(root, paths, full=False, reused=()):
    from ci_browser import command as browser_command

    jobs = jobs_for_paths(paths, override=full)
    available = commands(root)
    maven = available["eclipse"][0]
    distribution_dir = "server/target/distribution"
    distribution = distribution_dir + "/timekeeper-server.zip"
    steps = {"tooling": available["tooling"]}
    if jobs["api"]:
        steps["contract"] = available["contract"]
        steps["webdav-unit"] = [sys.executable, "-m", "unittest", "discover", "-s",
                                "server/scripts/tests", "-p", "test_webdav_sync.py", "-v"]
    if jobs["web"]:
        steps["web"] = available["web"]
    if jobs["server"]:
        commit = git(root, "rev-parse", "HEAD").decode().strip()
        group = server_group(jobs)
        if jobs["server_tests"] and group not in reused:
            steps[group] = [*available[group][:-1], "clean", "verify"]
        else:
            reactor = available["server"][:-1]
            if not jobs["server_tests"] or jobs["remarkable_tests"]:
                reactor += ["-pl", "app", "-am"]
            # A clean package removes the Surefire report used to launch the
            # packaged recovery fixture. Regenerate just that report on reuse.
            tests = (["-Dtest=InstanceRestoreRecoveryTest", "-Dsurefire.failIfNoSpecifiedTests=false"]
                     if jobs["full"] else ["-DskipTests"])
            steps["server-fixture"] = [*reactor, "clean", "package", *tests]
        steps["server-distribution"] = [sys.executable, "server/scripts/package_server.py",
                                         "--output", distribution_dir, "--commit", commit]
        if jobs["full"]:
            steps["instance-restore"] = [sys.executable, "server/scripts/instance_restore_acceptance.py",
                                         "--distribution", distribution]
        if jobs["server_tests"]:
            steps["server-http"] = [sys.executable, "server/scripts/acceptance.py", "--distribution", distribution]
        if jobs["server_tests"] and not jobs["remarkable_tests"]:
            steps["connect-distribution"] = [sys.executable, "server/scripts/package_connect.py",
                                              "--output", "server/target/connect-distribution", "--commit", commit]
    if jobs["web"]:
        for row in jobs["browser_matrix"]["include"]:
            shard = f"{row['shard']}/{row['shards']}"
            steps[f"browser-{shard}"] = browser_command(jobs["browser_specs"], shard)
        if jobs["full"]:
            https = [*browser_command([]), "--https"]
            steps["webdav-https"] = [sys.executable, "server/scripts/webdav_sync_acceptance.py",
                                     "--distribution", distribution]
            steps["mail-https"] = [*https, "--mail", "--grep", "first administrator|email recovery"]
            steps["notes-https"] = [*https, "--grep", "Notes shows WebDAV|read-only accounts can view the WebDAV connection|instance backup Administration"]
            steps["passkeys-https"] = [*https, "--passkeys", "--spec", "passkeys.spec.js"]
            steps["restore-https"] = [*https, "--restore", "--grep", "instance restore preparation"]
    if jobs["eclipse"]:
        if sys.platform.startswith("linux"):
            options = ["-Pother-os,jira-connector-tests"]
        elif os.name == "nt":
            options = ["-Pother-os", "-Didle-platform-tests"]
        else:
            options = ["-Didle-platform-tests"]
        steps["eclipse"] = eclipse_command(maven, *options, "-Dorg.eclipse.swtbot.search.timeout=20000")
    if jobs["remote_eclipse"] and sys.platform.startswith("linux"):
        # Match the installed-client reactor subset so ordinary desktop tests stay deselected.
        modules = [".", "common/timekeeper-domain", "common/timekeeper-service-api",
                   "common/timekeeper-http-client", *(f"eclipse/net.resheim.eclipse.timekeeper{suffix}"
                   for suffix in (".db", ".ui", "-feature", ".mylyn", ".mylyn-feature",
                                  ".remote-test", ".remote-mylyn-test"))]
        steps["installed-client"] = eclipse_command(
            maven, "-Premote-client-tests", "-pl", ",".join(modules), "-Dtimekeeper.native.dialog-tests=true",
            "-Dtimekeeper.remote.distribution=" + str(root / distribution))
    return steps, jobs


def check_document_links(path):
    """Check relative Markdown links outside fenced and inline code examples."""
    text = re.sub(r"^ *(`{3,}|~{3,}).*?^ *\1 *$", "", path.read_text(), flags=re.M | re.S)
    text = re.sub(r"(`+).*?\1", "", text)
    for link in re.findall(r"\]\(([^\s)]+)\)", text):
        url = urlsplit(link)
        if url.scheme or url.netloc or not url.path or url.path.startswith("/"):
            continue
        if not (path.parent / unquote(url.path)).exists():
            raise ValueError("Missing documentation link: " + link)


def quick_check(root, paths, base="HEAD"):
    errors = []
    diff = subprocess.run(["git", "diff", "--check", base, "--", *paths], cwd=root,
                          capture_output=True, text=True) if paths else None
    if diff and diff.returncode:
        errors.append(diff.stdout + diff.stderr)
    for name in paths:
        path = root / name
        if not path.is_file() or path.is_symlink():
            continue
        try:
            if name == "README.md" or name.startswith("docs/") and path.suffix == ".md":
                check_document_links(path)
            elif path.suffix == ".py":
                ast.parse(path.read_bytes(), filename=name)
            elif path.suffix == ".json":
                json.loads(path.read_text())
            elif path.suffix == ".toml":
                tomllib.loads(path.read_text())
            elif path.suffix in {".xml", ".target", ".launch", ".project", ".classpath"}:
                ET.parse(path)
            elif path.suffix in {".js", ".mjs"}:
                result = subprocess.run(["node", "--check", str(path)], cwd=root,
                                        capture_output=True, text=True, timeout=10)
                if result.returncode:
                    errors.append(name + ": " + result.stderr)
            elif path.name == "SKILL.md":
                text = path.read_text()
                front = text.split("---", 2)
                if len(front) != 3 or front[0].strip():
                    raise ValueError("Missing YAML frontmatter")
                fields = dict(re.findall(r"^(name|description):\s*(.+)$", front[1], re.M))
                if fields.get("name") != path.parent.name or not fields.get("description"):
                    raise ValueError("Skill needs its folder name and a triggering description")
        except (ValueError, SyntaxError, ET.ParseError, OSError, subprocess.TimeoutExpired) as error:
            errors.append(f"{name}: {error}")
    return errors


def receipt_path(root, mode):
    return root / "target" / "agent-quality" / (mode + ".json")


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(mode="w", dir=path.parent, delete=False) as stream:
        json.dump(value, stream, indent=2)
        temporary = Path(stream.name)
    temporary.replace(path)


def verified(root, required):
    identity = fingerprint(root)
    # The builder link is created only after the runner checks both revisions.
    # Reuse in local builds still requires the local affected report and environment.
    for mode in ("affected", "full", "quick", "pre-pr", "builder-affected"):
        try:
            receipt = json.loads(receipt_path(root, mode).read_text())
            if receipt["fingerprint"] != identity or receipt["passed"] is not True:
                continue
            checks = set(receipt["checks"])
            if "server" in checks:
                checks.add("server-remarkable")
            if set(required) <= checks:
                return True
        except (OSError, ValueError, KeyError, TypeError):
            pass
    return False


# These suites depend on source contents, not the Git commit or packaged output.
REUSABLE = {"web", "contract", "tooling"} | SERVER_CHECKS


def source_digest(root):
    """Keep validation valid across staging and committing identical files."""
    paths = git(root, "ls-files", "--cached", "--others", "--exclude-standard", "-z")
    files = {os.fsdecode(p): file_digest(root, os.fsdecode(p)) for p in paths.split(b"\0") if p}
    # A tracked deletion disappears from ls-files once staged.
    files = {p: digest for p, digest in files.items() if digest != "missing"}
    return hashlib.sha256(json.dumps(files, sort_keys=True).encode()).hexdigest()


def validation_environment():
    # Store only a digest. Tool options may include local credentials.
    keys = ("PATH", "JAVA_HOME", "JAVA_TOOL_OPTIONS", "MAVEN_ARGS", "MAVEN_OPTS",
            "NODE_OPTIONS", "npm_config_ignore_scripts", "PYTHONPATH")
    values = [sys.version, *(os.environ.get(key) for key in keys)]
    return hashlib.sha256(json.dumps(values).encode()).hexdigest()


def reusable_checks(root):
    try:
        receipt = json.loads(receipt_path(root, "affected").read_text())
        if (receipt["passed"] is not True or not 0 <= time.time() - receipt["created_at"] < 86400
                or receipt["environment"] != validation_environment()
                or receipt["source"] != source_digest(root)):
            return set()
        current = commands(root)
        return {name for name in REUSABLE if name in receipt["checks"]
                and receipt["commands"][name] == current[name]}
    except (OSError, ValueError, KeyError, TypeError):
        return set()


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--quick", action="store_true", help="Only syntax and diff checks")
    modes.add_argument("--affected", action="store_true", help="Affected command groups (default)")
    modes.add_argument("--full", action="store_true", help="All repository command groups; CI also runs acceptance")
    modes.add_argument("--pre-pr", action="store_true", help="Run locally available PR suites against the target branch")
    parser.add_argument("--ci-full", action="store_true", help="With --pre-pr, simulate the ci:full label")
    parser.add_argument("--server-timeout", type=int, default=CHECK_TIMEOUT, metavar="SECONDS",
                        help="Time limit for the server Maven verify step (default: %(default)s seconds)")
    parser.add_argument("--base", help="Comparison revision (PR target defaults to origin/main, otherwise HEAD)")
    parser.add_argument("--plan", action="store_true", help="Print selected checks without executing")
    parser.add_argument("--paths", nargs="+", help="Explicit repository-relative task paths; omit unrelated pre-existing work")
    args = parser.parse_args(argv)
    if args.server_timeout <= 0:
        parser.error("--server-timeout must be positive")
    mode = "pre-pr" if args.pre_pr else "quick" if args.quick else "full" if args.full else "affected"
    if not args.pre_pr and args.ci_full:
        parser.error("--ci-full requires --pre-pr")
    if args.pre_pr and args.paths:
        parser.error("--pre-pr checks the entire PR diff")
    base = args.base or ("origin/main" if args.pre_pr else "HEAD")
    try:
        if args.pre_pr:
            target = git(ROOT, "rev-parse", "--verify", base + "^{commit}").decode().strip()
            base = git(ROOT, "merge-base", target, "HEAD").decode().strip()
            paths = pre_pr_paths(ROOT, target, base)
        else:
            paths = changed_paths(ROOT, base)
        if args.paths:
            if any(Path(p).is_absolute() or ".." in Path(p).parts for p in args.paths):
                raise ValueError("--paths must stay inside the repository")
            paths = sorted(set(args.paths))
        reused = set()
        if args.pre_pr:
            if not args.ci_full:
                reused = reusable_checks(ROOT)
            available, jobs = pre_pr_commands(ROOT, paths, args.ci_full, reused)
            reused.intersection_update(set(available) | ({server_group(jobs)} if jobs["server_tests"] else set()))
            if reused:
                print("Reusing successful affected checks: " + ", ".join(sorted(reused)))
                for name in reused:
                    available.pop(name, None)
            checks = ["quick", *available]
            print("Desktop CI matrix: " + ("selected" if jobs["eclipse"] else "skipped"))
            if jobs["containers"]:
                print("Container and Synology suites require separate deployment fixtures.")
            if jobs["remote_eclipse"] and "installed-client" not in available:
                print("Installed-client CI requires Linux with a display or Xvfb.")
        else:
            checks = select_checks(paths, mode)
            available = commands(ROOT)
        print("Dagsverk quality: " + ", ".join(checks), flush=True)
        if args.plan:
            for check in checks:
                print(check + ": " + ("syntax and diff checks" if check == "quick" else (subprocess.list2cmdline(available[check]) if os.name == "nt" else shlex.join(available[check]))))
            return 0
        if args.pre_pr and jobs["server"] and git(ROOT, "status", "--porcelain"):
            raise ValueError("Packaged acceptance requires a clean committed checkout. Commit the changes before running --pre-pr.")
        before = fingerprint(ROOT)
        reusable = REUSABLE.intersection(checks) if mode == "affected" else set()
        source = source_digest(ROOT) if reusable else None
        results = [{"check": name, "exit_code": 0, "reused": True} for name in sorted(reused)]
        for check in checks:
            print("Checking " + check, flush=True)
            if check == "quick":
                errors = quick_check(ROOT, paths, base)
                for error in errors:
                    print(error, file=sys.stderr)
                code = int(bool(errors))
            else:
                try:
                    timeout = args.server_timeout if check in SERVER_CHECKS else CHECK_TIMEOUT
                    code = subprocess.run(available[check], cwd=ROOT, check=False, timeout=timeout).returncode
                except (OSError, subprocess.TimeoutExpired) as error:
                    print(str(error), file=sys.stderr)
                    code = 1
            results.append({"check": check, "exit_code": code})
            if code:
                break
        unchanged = before == fingerprint(ROOT)
        passed = unchanged and len(results) == len(checks) + len(reused) and all(r["exit_code"] == 0 for r in results)
        write_json(receipt_path(ROOT, mode), {"fingerprint": before, "base": base,
                   "source": source, "environment": validation_environment(),
                   "commands": {name: available[name] for name in reusable},
                   "mode": mode, "checks": [r["check"] for r in results], "passed": passed,
                   "results": results, "created_at": time.time()})
        if not unchanged:
            print("Source changed during validation; rerun checks for the final source.", file=sys.stderr)
        return 0 if passed else 1
    except (OSError, subprocess.CalledProcessError, ValueError) as error:
        print("Quality checks unavailable: " + str(error), file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
