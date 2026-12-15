"""Check local prerequisite reporting independently of the CI runner's tools."""
from contextlib import redirect_stdout
import io
import sys
import unittest
from unittest.mock import patch

from scripts import check_dev_environment as environment


class GitHubCliTest(unittest.TestCase):
    def test_local_cli_requirement(self):
        for result, expected in [
            ((False, "gh not found"), 1),
            ((True, "gh version 2.98.9"), 1),
            ((True, "gh version 2.99.0 (2026-01-01)"), 0),
            ((True, "gh version 2.107.0 (2026-12-10)"), 0),
            ((True, "unrecognized version"), 1),
        ]:
            def run(command):
                return {("git", "--version"): (True, "git version 2.43"),
                        ("gh", "--version"): result}[tuple(command)]

            with (self.subTest(result=result), patch.object(sys, "argv", ["check", "tooling"]),
                  patch.object(sys, "version_info", (3, 13, 0)), patch.object(environment, "run", run),
                  redirect_stdout(io.StringIO()) as output):
                self.assertEqual(environment.main(), expected)
                if expected:
                    self.assertIn("Install or upgrade GitHub CLI", output.getvalue())
