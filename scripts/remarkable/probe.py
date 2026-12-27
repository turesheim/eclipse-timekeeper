"""Offline #827 experiment. Only synthetic inputs, no device or cloud writes."""

import argparse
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
        (directory / "typed.md").write_bytes((FRONTMATTER + text).encode())
    (directory / "original.rm").write_bytes(data)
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
