"""Compare successive local rmdoc exports with the packaged Dagsverk reader. No pairing or uploads."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile

from check_cloud import client


def fingerprint(path, limit):
    if not path.is_file() or path.stat().st_size > limit:
        raise ValueError('Missing or oversized input')
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').digest()


def compare(classes, exports, source=None, expect=None, *, steps=None, ink_only=False, quiet=False):
    if ink_only and any(item is not None for item in (source, expect, steps)):
        raise ValueError('Ink-only comparison cannot validate Markdown')
    if steps is not None and (expect is not None or len(steps) != len(exports) - 1):
        raise ValueError('Supply one expected Markdown file per step or a single final expectation')
    inputs = [(path, 64 << 20) for path in exports]
    inputs.extend((path, 4 << 20) for path in (source, expect, *(steps or ())) if path)
    original = [fingerprint(*item) for item in inputs]
    # Keep private paths off process command lines and out of diagnostics.
    data = json.dumps(dict(exports=exports, source=source, expect=expect, steps=steps, inkOnly=ink_only),
                      default=str).encode()
    result = subprocess.run(['java', '-Djava.awt.headless=true', '-Xmx1g', '-cp', f'{classes}:{classes}/*',
                             'net.resheim.timekeeper.server.ExportCheck'], input=data, timeout=240, capture_output=True)
    if original != [fingerprint(*item) for item in inputs]:
        raise ValueError('An input changed during comparison')
    status = {0: b'PASS ', 1: b'BLOCKED ', 2: b'REVIEW '}.get(result.returncode)
    lines = (result.stdout + result.stderr).splitlines()
    if not status or not any(line.startswith(status) for line in lines):
        raise ValueError('The comparison process failed')
    if not quiet:
        for line in lines:
            if line.startswith((b'Step ', b'Compared ', b'Final Markdown ', b'PASS ', b'REVIEW ', b'BLOCKED ')):
                print(line.decode())
    return result.returncode


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--distribution', type=Path, required=True, help='Trusted server ZIP with adjacent checksum')
    parser.add_argument('--source', type=Path, help='Exact starting Markdown, including any hidden frontmatter')
    parser.add_argument('--ink-only', action='store_true', help='Compare handwriting without typed text or placed images')
    expectations = parser.add_mutually_exclusive_group()
    expectations.add_argument('--expect', type=Path, help='Require exact final Markdown bytes')
    expectations.add_argument('--expect-step', type=Path, action='append', metavar='FILE',
                              help='Repeat in order for every export after the first, including the final one')
    parser.add_argument('exports', type=Path, nargs='+', help='Two to sixteen exports in chronological order')
    args = parser.parse_args()
    if not 2 <= len(args.exports) <= 16:
        parser.error('Supply two to sixteen exports')
    if args.ink_only and (args.source or args.expect or args.expect_step):
        parser.error('--ink-only cannot be combined with Markdown options')
    if args.expect_step and len(args.expect_step) != len(args.exports) - 1:
        parser.error('Supply --expect-step once for every export after the first')
    os.umask(0o077)
    with tempfile.TemporaryDirectory() as work:
        classes = client(Path(work), args.distribution, ('ExportCheck.java',))
        try:
            return compare(classes, args.exports, args.source, args.expect, steps=args.expect_step, ink_only=args.ink_only)
        except (OSError, ValueError, subprocess.TimeoutExpired):
            raise SystemExit('Cannot verify all local inputs. Keep every original.') from None


if __name__ == '__main__':
    raise SystemExit(main())
