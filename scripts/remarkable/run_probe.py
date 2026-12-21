"""In-memory v6 text experiment for trusted local exports. Never publishes a candidate."""

from dataclasses import replace
from io import BytesIO
import logging
from pathlib import Path
import re
from struct import pack, unpack_from
import sys
from zipfile import ZipFile

import rmscene as rm
from rmscene.text import TextDocument, expand_text_items

from audit import HEADER, records


def require(ok):
    if not ok:
        raise ValueError("Unsupported scene or unexpected change")


def split(page):
    """Keep the entire style, geometry and scene tail opaque, including unknown bytes."""
    chunks = list(records(page))
    index, = (i for i, block in enumerate(chunks) if block[7] == 7)
    root = chunks[index]
    # v1 root, end-marker ID, text container, nested run lists, then style container.
    require(root[4:12] == bytes.fromhex("000101071f00002c"))
    container = 16 + unpack_from("<I", root, 12)[0]
    end = 21 + unpack_from("<I", root, 17)[0]
    require(root[16] == root[21] == 0x1c and 26 + unpack_from("<I", root, 22)[0] == end)
    require(26 < end < container < len(root) and root[end] == 0x2c)
    require(end + 5 + unpack_from("<I", root, end + 1)[0] == container)
    return (HEADER + b"".join(chunks[:index]), root[16:end], root[end:container],
            root[container:], b"".join(chunks[index + 1:]))


def splice(page, runs):
    prefix, _, styles, geometry, suffix = split(page)
    content = runs + styles
    body = bytes.fromhex("1f00002c") + pack("<I", len(content)) + content + geometry
    return prefix + pack("<I", len(body)) + bytes.fromhex("00010107") + body + suffix


def run_bytes(items):
    # Never send styles, geometry or any other record through the writer.
    stream = BytesIO()
    writer = rm.TaggedBlockWriter(stream)
    with writer.write_subblock(1), writer.write_subblock(1):
        writer.data.write_varuint(len(items))
        for item in items:
            rm.text_item_to_stream(item, writer)
    return stream.getvalue()


class LossyRunError(ValueError):
    """A no-edit serialization lost or altered bytes inside the run list."""


def read(page):
    blocks = list(rm.read_blocks(BytesIO(page)))
    require(not any(isinstance(block, rm.UnreadableBlock) for block in blocks))
    root, = (b for b in blocks if isinstance(b, rm.RootTextBlock))
    items = list(root.value.items.sequence_items())
    if splice(page, run_bytes(items)) != page:
        raise LossyRunError()
    # Bound expansion of deleted runs before the reader allocates placeholders.
    require(sum(i.deleted_length or (len(i.value) if isinstance(i.value, str) else 1)
                for i in items) <= 100_000)
    chars = list(expand_text_items(items))
    order = rm.CrdtSequence(chars).items()
    require(len(order) == len(chars))
    paragraphs = TextDocument.from_scene_item(root.value).contents
    text = "\n".join(map(str, paragraphs))
    require(text == "".join(value for _, value in order if isinstance(value, str)))
    return items, order, text


def edit(page, target, replacement, counter):
    runs, order, text = read(page)
    # Identify a contiguous word by its original CRDT start, never by a global text search.
    index, = (i for i, run in enumerate(runs) if run.item_id == target.item_id)
    require(runs[index] == target and target.deleted_length == 0 and isinstance(target.value, str))
    match = re.search(r"[^\W\d_]{2,}", target.value)
    require(match is not None)
    start, end = match.span()
    author = target.item_id.part1

    def at(offset):
        return rm.CrdtId(author, target.item_id.part2 + offset)

    # Reserved only in this isolated experiment. No provider counter allocation is implied.
    inserted = [rm.CrdtId(author, counter + i) for i in range(len(replacement))]
    removed = [at(i) for i in range(start, end)]
    ids = [key for key, _ in order]
    require(not set(inserted).intersection(ids))
    pos = ids.index(removed[0])
    require(ids[pos:pos + len(removed)] == removed)
    parts = []
    if start:
        parts.append(replace(target, value=target.value[:start], right_id=removed[0]))
    parts.append(rm.CrdtSequenceItem(removed[0], at(start - 1) if start else target.left_id,
                                     inserted[0], len(removed), ""))
    new = rm.CrdtSequenceItem(inserted[0], removed[-1],
                              at(end) if end < len(target.value) else target.right_id, 0, replacement)
    parts.append(new)
    if end < len(target.value):
        parts.append(replace(target, item_id=at(end), left_id=inserted[-1], value=target.value[end:]))
    runs[index:index + 1] = parts
    candidate = splice(page, run_bytes(runs))
    _, after, updated = read(candidate)
    expected = order[:pos] + [(key, "") for key in removed] + list(zip(inserted, replacement))
    require(after == expected + order[pos + len(removed):])
    offset = sum(len(value) for _, value in order[:pos] if isinstance(value, str))
    require(updated == text[:offset] + replacement + text[offset + len(removed):])
    require(text != updated and splice(candidate, split(page)[1]) == page)
    return candidate, new


def exercise(page):
    items, _, _ = read(page)
    target = next(item for item in items
                  if isinstance(item.value, str) and re.search(r"[^\W\d_]{2,}", item.value))
    first, inserted = edit(page, target, "Tyttebær", 1_000_000)
    second, _ = edit(first, inserted, "Øy", 1_000_100)
    require(splice(second, split(page)[1]) == page)


def check(path):
    with ZipFile(path) as archive:
        pages = [entry for entry in archive.infolist() if entry.filename.endswith(".rm")]
        require(len(pages) == 1 and pages[0].file_size <= 32 * 1024 * 1024)
        exercise(archive.read(pages[0]))
    print("PASS: two in-memory edits preserved styles, geometry and all non-text records")


if __name__ == "__main__":
    logging.disable(logging.CRITICAL)
    try:
        check(Path(sys.argv[1]))
    except LossyRunError:
        sys.exit("BLOCKED: text run bytes changed without edits")
    except Exception:
        sys.exit("BLOCKED: could not verify both edits")
