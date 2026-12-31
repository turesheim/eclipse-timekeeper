"""Offline #827 experiment. Only synthetic inputs, no device or cloud writes."""

import argparse
from dataclasses import replace
from io import BytesIO
from pathlib import Path
from uuid import UUID

import rmscene as rm
from rmscene import scene_items as scene
from rmscene.text import TextDocument

AUTHOR = UUID("01638b7d-7cba-45cc-b86a-f54f3cc860dc")
FRONTMATTER = "---\ntitle: Test\n---\n"
PROSE = """# Blåbær 🫐

Første avsnitt.
- [ ] Les [[Øya]] og ==tekst==

```python
print("æøå")
```"""
TABLE = """| Dag | Antall |
| --- | ---: |
| Søn | 2 |"""
PHOTO = "![Foto](foto.png)"
BODY = "\n\n".join((PROSE, TABLE, PHOTO))


def encode(blocks):
    stream = BytesIO()
    rm.write_blocks(stream, blocks)
    return stream.getvalue()


POINTS = [(300, 300), (310, 310), (330, 280)]


def mixed_scene(text):
    blocks = list(rm.simple_text_document(text, AUTHOR))
    layer = next(b.item.value for b in blocks if isinstance(b, rm.SceneGroupItemBlock))
    stroke = scene.Line(
        color=scene.PenColor.BLACK,
        tool=scene.Pen.FINELINER_2,
        points=[scene.Point(x, y, 20, 45, 8, 128) for x, y in POINTS],
        thickness_scale=1.0,
        starting_length=0.0,
    )
    end = rm.CrdtId(0, 0)
    item = rm.CrdtSequenceItem(rm.CrdtId(1, 500), end, end, 0, stroke)
    blocks.append(rm.SceneLineItemBlock(layer, item))
    return encode(blocks)


def arrow_edits(pen, previous, start, finish):
    """Model a move as deleting an added stroke and drawing it elsewhere."""
    arrow = [(0, 0), (3, 23), (2, 49), (0, 79), (-25, 54), (0, 79), (27, 55)]

    def mark(counter, left, x, y):
        points = [scene.Point(x + dx, y + dy, 20, 45, 24, 128) for dx, dy in arrow]
        stroke = replace(pen.item.value, points=points, color=scene.PenColor.BLUE)
        item = rm.CrdtSequenceItem(rm.CrdtId(1, counter), left, rm.CrdtId(0, 0), 0, stroke)
        return rm.SceneLineItemBlock(pen.parent_id, item)

    def erased(block):
        return replace(block, item=replace(block.item, deleted_length=1, value=None))

    first = mark(800, previous, *start)
    second = mark(801, first.item.item_id, *finish)
    yield 'added', [first], first
    yield 'moved', [erased(first), second], second
    yield 'erased', [erased(first), erased(second)], None


def diagram_records(directory):
    # The synthetic writer places a single image (1,601) in layer (0,11).
    # Append only pen records, leaving the original image scene byte-for-byte intact.
    pen, = (b for b in rm.read_blocks(BytesIO(mixed_scene('Test'))) if isinstance(b, rm.SceneLineItemBlock))
    header = encode([])
    for stage, history, _ in arrow_edits(pen, rm.CrdtId(1, 601), (-75, 205), (65, 230)):
        page = encode(history)
        if not page.startswith(header):
            raise ValueError('Unexpected scene header')
        (directory / f'diagram-{stage}.records').write_bytes(page[len(header):])


def pen_edits(directory, original):
    blocks = list(rm.read_blocks(BytesIO(original)))
    pen, = (b for b in blocks if isinstance(b, rm.SceneLineItemBlock))
    for stage, history, live in arrow_edits(pen, blocks[-1].item.item_id, (-70, 575), (-240, 825)):
        page = encode([*blocks, *history])
        if not page.startswith(original):
            raise ValueError('A pen edit changed an existing record')
        tree = rm.read_tree(BytesIO(page))
        lines = [item for item in tree.walk() if isinstance(item, scene.Line)]
        expected = [pen.item.value] + ([live.item.value] if live else [])
        if lines != expected:
            raise ValueError('Unexpected live strokes after a pen edit')
        (directory / f'pen-{stage}.rm').write_bytes(page)
    print('PASS synthetic pen addition, movement and erasure with original scene records intact')


def check_scene(data, expected):
    tree = rm.read_tree(BytesIO(data))
    stroke, = (item for item in tree.walk() if isinstance(item, scene.Line))
    if [(p.x, p.y) for p in stroke.points] != POINTS:
        raise ValueError("Stroke coordinates changed")
    document = TextDocument.from_scene_item(tree.root_text)
    if "\n".join(map(str, document.contents)) != expected:
        raise ValueError("Decoded paragraphs differ from literal Markdown")
    blocks = list(rm.read_blocks(BytesIO(data)))
    info, = (block for block in blocks if isinstance(block, rm.PageInfoBlock))
    if info.text_chars_count != len(expected) + 1 or info.text_lines_count != expected.count("\n") + 1:
        raise ValueError("Page counters disagree with visible text")
    if any(isinstance(b, rm.UnreadableBlock) for b in blocks):
        raise ValueError("Unexpected unreadable record")
    if encode(blocks) != data:
        raise ValueError("Scene changed on no-op rewrite")
    return blocks


def run(directory, images):
    directory.mkdir(parents=True, exist_ok=False)
    (directory / "source.md").write_bytes((FRONTMATTER + BODY).encode())
    text = PROSE if images else BODY
    data = mixed_scene(text)
    if images:
        from images import add_images
        data = add_images(data)
        diagram_records(directory)
        (directory / "typed.md").write_bytes((FRONTMATTER + text).encode())
    (directory / "original.rm").write_bytes(data)
    pen_edits(directory, data)
    expected = text
    for number, word in enumerate(("Midtre", "Tredje"), 1):
        blocks = check_scene(data, expected)
        # Only this generated single-run fixture. Replacing a run does not
        # implement CRDT edits or establish safe anchoring on a real tablet.
        root, = (b for b in blocks if isinstance(b, rm.RootTextBlock))
        item, = root.value.items.sequence_items()
        previous = item.value
        expected = text.replace("Første", word)
        if images:
            (directory / f"typed-{number}.md").write_bytes((FRONTMATTER + expected).encode())
        item.value = expected
        updated = encode(blocks)
        decoded = check_scene(updated, expected)
        edited, = (b for b in decoded if isinstance(b, rm.RootTextBlock))
        run_item, = edited.value.items.sequence_items()
        run_item.value = previous
        if encode(decoded) != data:
            raise ValueError("Reverting only text failed to restore scene bytes")
        data = updated
        (directory / f"edit-{number}.rm").write_bytes(data)
    print("PASS: two text rewrites with reversible scene bytes")

    # Future block type with non-default minimum/current versions.
    stream = BytesIO()
    writer = rm.TaggedBlockWriter(stream)
    with writer.write_block(250, 2, 3):
        writer.data.write_bytes(b"opaque")
    unknown = data + stream.getvalue()
    (directory / "unknown.rm").write_bytes(unknown)
    blocks = list(rm.read_blocks(BytesIO(unknown)))
    if not isinstance(blocks[-1], rm.UnreadableBlock):
        raise ValueError("Expected unknown record")
    # Diagnostic in memory only. Never publish this reserialization.
    candidate = encode(blocks)
    print("BLOCKED: unknown record. Original and rewritten tails:",
          unknown[len(data):].hex(), candidate[len(data):].hex())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="New synthetic fixture directory")
    parser.add_argument("--images", action="store_true")
    args = parser.parse_args()
    run(args.output, args.images)
