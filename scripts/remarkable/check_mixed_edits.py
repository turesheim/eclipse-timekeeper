"""Compare two offline Dagsverk edit proposals with an independent reader. No cloud or output archives."""

import argparse
from io import BytesIO
import logging
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
import tempfile

from check_cloud import IMAGE_REVISION, IMAGE_SHA256, client, verify
from check_exports import fingerprint


def pages(data):
    """The private Java process returns the original and two v6 scenes, never the whole archive."""
    stream = BytesIO(data)
    for _ in range(3):
        length, = struct.unpack('>I', stream.read(4))
        if not 0 < length <= 32 << 20:
            raise ValueError('Unexpected page length')
        page = stream.read(length)
        if len(page) != length:
            raise ValueError('Incomplete page')
        yield page
    if stream.read(1):
        raise ValueError('Unexpected output')


def check_pages(data):
    # Import only after installing the digest-checked reader at the front of the module path.
    import rmscene as rm
    from audit import records
    from run_probe import read, require, split

    def retained(scene):
        blocks = list(records(scene))
        # Only typed runs, the author list and text counts can change.
        return ([b[4:8] for b in blocks], [b for b in blocks if b[7] not in (7, 9, 10)], split(scene)[2:4])

    def authors(scene, text):
        blocks = list(rm.read_blocks(BytesIO(scene)))
        authors, = (b for b in blocks if b.BLOCK_TYPE == 9)
        counts, = (b for b in blocks if b.BLOCK_TYPE == 10)
        require(counts.text_chars_count == len(text) + 1 and counts.text_lines_count == text.count('\n') + 1)
        return authors.author_uuids

    def visible(order):
        return [key for key, value in order if isinstance(value, str) and value]

    original, first, second = pages(data)
    _, order, text = read(original)
    word = re.search(r'[^\W\d_]{4,}', text)
    require(word is not None)
    start = word.start() + 2
    ids = visible(order)
    require(len(ids) == len(text))
    unchanged = retained(original)
    registered = authors(original, text)
    for scene, replacement in ((first, 'aø'), (second, 'ø😊')):
        _, after, actual = read(scene)
        require(actual == text[:start] + replacement + text[start + 1:])
        current = visible(after)
        require(current[:start] == ids[:start] and current[start + len(replacement):] == ids[start + 1:])
        require(retained(scene) == unchanged)
        updated = authors(scene, actual)
        require(len(updated) == len(registered) + 1 and registered.items() <= updated.items())
        require(len(set(updated.values()) - set(registered.values())) == 1)
        registered = updated


def check_mixed_edits(classes, path):
    digest = fingerprint(path, 64 << 20)
    try:
        with tempfile.TemporaryDirectory() as scratch:
            result = subprocess.run(['java', '-Djava.awt.headless=true', '-Djava.io.tmpdir=' + scratch,
                                     '-Xmx768m', '-cp', f'{classes}:{classes}/*',
                                     'net.resheim.timekeeper.server.MixedEditCheck'],
                                    input=str(path).encode(), capture_output=True, timeout=240, check=True)
        check_pages(result.stdout)
    finally:
        if fingerprint(path, 64 << 20) != digest:
            raise ValueError('The input changed')
    print('PASS two offline edits, unchanged surrounding text IDs, ink, images, opaque data and previews')
    print('PASS both automatic updates held for layout review. Original file unchanged.')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--distribution', type=Path, required=True, help='Trusted server ZIP and adjacent checksum')
    parser.add_argument('--images', type=Path, required=True, help='Pinned experimental reader ZIP')
    parser.add_argument('export', type=Path, help='Trusted local mixed notebook with one page containing text')
    args = parser.parse_args()
    os.umask(0o077)
    logging.disable(logging.CRITICAL)
    verify(args.images, IMAGE_SHA256)
    sys.path.insert(0, str(args.images.resolve() / f'rmscene-{IMAGE_REVISION}' / 'src'))
    with tempfile.TemporaryDirectory() as work:
        classes = client(Path(work), args.distribution, ('MixedEditCheck.java',))
        try:
            check_mixed_edits(classes, args.export)
        except Exception:
            # A reader error can include private text, identifiers, paths or bytes.
            raise SystemExit('BLOCKED cannot verify both edits and the layout hold. Keep the original.') from None


if __name__ == '__main__':
    main()
