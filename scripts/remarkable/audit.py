"""Local no-op round-trip check for trusted .rmdoc exports. Never writes an archive."""

from collections import Counter
from io import BytesIO
import logging
from pathlib import Path
from struct import unpack_from
import sys
from zipfile import ZipFile

import rmscene as rm

from probe import encode

HEADER = b"reMarkable .lines file, version=6          "


def records(data):
    if not data.startswith(HEADER):
        raise ValueError("Unknown scene version")
    offset = len(HEADER)
    while offset < len(data):
        length, = unpack_from("<I", data, offset)
        end = offset + 8 + length
        if end > len(data):
            raise ValueError("Truncated block")
        yield data[offset:end]
        offset = end


def compare(page, archive, name):
    blocks = list(rm.read_blocks(BytesIO(page)))
    if any(isinstance(block, rm.UnreadableBlock) for block in blocks):
        raise ValueError("Unreadable block")
    strokes = live = deleted = 0
    for block in blocks:
        if isinstance(block, rm.SceneLineItemBlock) and block.item.value is not None:
            strokes += 1
        if block.BLOCK_TYPE == 15:
            if block.item.value is None:
                deleted += 1
            else:
                live += 1
    if live:
        # The experimental reader resolves the declaration UUID into a filename.
        tree = rm.read_tree(BytesIO(page))
        images = [item for item in tree.walk() if isinstance(item, rm.scene_items.Image)]
        if len(images) != live:
            raise ValueError("Unresolved image")
        for image in images:
            if not image.filename or "/" in image.filename or len(image.vertices) != 16:
                raise ValueError("Unsupported placement")
            member = name.removesuffix(".rm") + "/" + image.filename
            with archive.open(member) as stream:
                if stream.read(8) != b"\x89PNG\r\n\x1a\n":
                    raise ValueError("Expected a PNG attachment")
    print(f"Strokes: {strokes}, linked PNGs: {live}, empty image items: {deleted}")
    candidate = encode(blocks)
    changes = Counter()
    for before, after in zip(records(page), records(candidate), strict=True):
        if before != after:
            changes[before[7], len(after) - len(before)] += 1
    return changes


def audit(path):
    failed = False
    with ZipFile(path) as archive:
        names = archive.namelist()
        pages = [name for name in names if name.endswith(".rm")]
        if not pages or len(names) != len(set(names)):
            raise ValueError("Missing page or duplicate member")
        for index, name in enumerate(pages, 1):
            if archive.getinfo(name).file_size > 32 * 1024 * 1024:
                raise ValueError("Page too large")
            changes = compare(archive.read(name), archive, name)
            if not changes:
                print(f"Page {index}: identical scene bytes")
            for (kind, delta), count in sorted(changes.items()):
                print(f"BLOCKED page {index}: {count} changed type {kind} record(s), {delta:+d} bytes each")
                failed = True
    return int(failed)


if __name__ == "__main__":
    # Codec warnings and exception messages can include private user content.
    logging.disable(logging.CRITICAL)
    try:
        result = audit(Path(sys.argv[1]))
    except Exception:
        print("BLOCKED: unable to verify all scenes", file=sys.stderr)
        result = 2
    sys.exit(result)
