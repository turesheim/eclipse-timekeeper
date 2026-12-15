#!/usr/bin/env python3
"""Check prerequisites for selected local Dagsverk verification suites."""

import argparse
import os
from pathlib import Path
import re
import shutil
import socket
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "server/web"
PROFILES = ("tooling", "contract", "web", "server", "browser", "eclipse")
GUIDE = "docs/development/REPOSITORY.md#local-environment-setup"
BROWSER_GUIDE = "docs/development/WEB-ACCEPTANCE.md#unit-checks-and-browser-prerequisites"


def run(command, directory=ROOT):
    try:
        result = subprocess.run(command, cwd=directory, capture_output=True,
                                text=True, timeout=20, check=False)
    except (OSError, subprocess.TimeoutExpired) as error:
        return False, str(error)
    return result.returncode == 0, (result.stdout + result.stderr).strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("profiles", nargs="+", choices=PROFILES)
    parser.add_argument("--browser", action="append", choices=("chromium", "webkit", "firefox"),
                        help="Engine to launch for the browser profile. Default: Chromium.")
    parser.add_argument("--https", action="store_true", help="Also check the HTTPS fixture's OpenSSL dependency.")
    args = parser.parse_args()
    profiles = set(args.profiles)
    if (args.browser or args.https) and "browser" not in profiles:
        parser.error("--browser and --https require the browser profile")
    if "browser" in profiles:
        profiles.update(("web", "server"))
    if profiles & {"server", "eclipse"}:
        profiles.add("contract")

    failures = []

    def check(label, passed, remedy):
        print(f"{'OK' if passed else 'MISSING OR UNUSABLE'}  {label}")
        if not passed:
            failures.append(remedy)

    check(f"Python 3.13 or 3.14 (found {sys.version.split()[0]})",
          sys.version_info[:2] in {(3, 13), (3, 14)},
          "Install Python 3.13 or 3.14, create and activate the documented virtual environment, then rerun with its Python.")
    check("Git", run(["git", "--version"])[0], "Install Git and put it on PATH.")
    success, output = run(["gh", "--version"])
    version = re.match(r"gh version (\d+)\.(\d+)\.(\d+)(?=\s|$)", output)
    check(f"GitHub CLI 2.99.0 or later (found {version[0] if version else 'no usable gh'})",
          success and version is not None and tuple(map(int, version.groups())) >= (2, 99, 0),
          "Install or upgrade GitHub CLI at https://cli.github.com/ and put gh first on PATH. "
          "Run gh --version to verify support for PR attachments.")
    if "contract" in profiles:
        check("Python OpenAPI validators",
              run([sys.executable, "-c", "import openapi_spec_validator, jsonschema"])[0],
              "Run python -m pip install -r common/api/tests/requirements.txt in the active virtual environment.")
    if profiles & {"server", "eclipse"}:
        for executable, flag in (("java", "-version"), ("javac", "-version")):
            success, version = run([executable, flag])
            check(f"{executable} 21", success and bool(re.search(r'\b(?:version "|javac )21(?:[."\s]|$)', version)),
                  "Install JDK 21, set JAVA_HOME to that JDK, and put its bin directory first on PATH.")
        if java_home := os.environ.get("JAVA_HOME"):
            javac = Path(java_home) / "bin" / ("javac.exe" if os.name == "nt" else "javac")
            success, version = run([str(javac), "-version"])
            check("JAVA_HOME points to JDK 21", success and bool(re.match(r"javac 21(?:\.|$)", version)),
                  "Set JAVA_HOME to the JDK 21 directory used by the Maven wrapper.")
        wrapper = ROOT / ("mvnw.cmd" if os.name == "nt" else "mvnw")
        check("Repository Maven wrapper", wrapper.is_file() and
              (os.name == "nt" or os.access(wrapper, os.X_OK)),
              "Use a complete Git checkout with the Maven wrapper executable on Unix.")
    if "web" in profiles:
        success, version = run(["node", "--version"])
        node = success and version.startswith("v24.")
        npm = run(["npm.cmd" if os.name == "nt" else "npm", "--version"])[0]
        check(f"Node.js 24 (found {version if success else 'none'})", node,
              "Install Node.js 24 with npm and put both on PATH.")
        check("npm", npm, "Install Node.js 24 with npm and put both on PATH.")
        if npm:
            packages = run(["npm.cmd" if os.name == "nt" else "npm", "ls", "--all"], WEB)[0]
            check("Web npm dependencies", packages, "Run npm ci --ignore-scripts --prefix server/web.")
            if node and packages and "browser" in profiles:
                for engine in dict.fromkeys(args.browser or ["chromium"]):
                    success, output = run(["node", "-e", "const { chromium, webkit, firefox } = require('@playwright/test');"
                                           "({ chromium, webkit, firefox })[process.argv[1]].launch()"
                                           ".then(browser => browser.close()).catch(error => {console.error(error.message); process.exitCode = 1;});",
                                           engine], WEB)
                    check(f"Playwright {engine} headless launch", success,
                          f"Run npm exec --prefix server/web -- playwright install --with-deps {engine}. See {BROWSER_GUIDE}.")
                    if not success:
                        print(output)
    if args.https:
        check("OpenSSL for HTTPS fixtures", run(["openssl", "version"])[0],
              "Install OpenSSL and put the openssl executable on PATH.")
    if profiles & {"server", "browser"}:
        try:
            with socket.socket() as listener:
                listener.bind(("127.0.0.1", 0))
            loopback = True
        except OSError:
            loopback = False
        check("Loopback socket binding", loopback,
              "Run local server tests in an environment that permits binding to 127.0.0.1. "
              f"See {GUIDE}.")
    if "eclipse" in profiles and sys.platform.startswith("linux"):
        check("Linux X11 display or Xvfb", bool(os.environ.get("DISPLAY")) or
              all(shutil.which(tool) for tool in ("xvfb-run", "Xvfb", "xauth")),
              "Use an X11 session or install Xvfb and xauth for headless Eclipse tests.")

    if failures:
        print(f"\nSetup instructions: {GUIDE}")
        for remedy in dict.fromkeys(failures):
            print(f"- {remedy}")
        return 1
    print("\nPrerequisites passed. Run the selected verification suites to test behavior.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
