"""Independent decoding checks for the Java-generated synthetic edits."""

from io import BytesIO
from pathlib import Path
import sys
import json
from struct import pack, unpack_from
from zipfile import ZipFile, ZipInfo

import rmscene as rm
from rmscene.text import TextDocument, expand_text_items

from audit import records
from probe import BODY, FRONTMATTER, PROSE, check_scene, encode


def read_page(data):
    blocks = list(rm.read_blocks(BytesIO(data)))
    root, = (b for b in blocks if isinstance(b, rm.RootTextBlock))
    rest = encode(b for b in blocks if b is not root)
    chars = list(expand_text_items(root.value.items.sequence_items()))
    values = {item.item_id: item.value for item in chars}
    if len(values) != len(chars):
        raise ValueError("Reused character identifier")
    document = TextDocument.from_scene_item(root.value)
    return rest, values, "\n".join(map(str, document.contents))


def archive_members(path, expected):
    with ZipFile(path) as archive:
        names = archive.namelist()
        content, = (name for name in names if name.endswith(".content"))
        document = content.removesuffix(".content")
        manifest = json.loads(archive.read(content))
        page, = manifest["cPages"]["pages"]
        scene = f"{document}/{page['id']}.rm"
        required = {
            content, document + ".metadata", document + ".pagedata", scene
        }
        photo = path.with_name("foto.png")
        if photo.exists():
            from images import check_images
            check_images(archive.read(scene))
            folder = f"{document}/{page['id']}/"
            required.update({folder + "foto.png", folder + "table.png"})
            if archive.read(folder + "foto.png") != photo.read_bytes():
                raise ValueError("Changed attachment bytes")
            table = archive.read(folder + "table.png")
            if not table.startswith(b"\x89PNG\r\n\x1a\n") or table[16:24] != bytes.fromhex("0000014000000078"):
                raise ValueError("Expected a 320 by 120 table PNG")
        if len(names) != len(required) or set(names) != required:
            raise ValueError("Incomplete or duplicate archive members")
        if archive.read(scene) != expected or manifest["fileType"] != "notebook":
            raise ValueError("Archive does not contain the expected notebook page")
        return {name: archive.read(name) for name in names if name != scene}


def extended_style(page):
    """Simulate a style outside the wheel's vocabulary with seven unparsed bytes."""
    root, = (record for record in records(page) if record[7] == 7)
    # This synthetic single-style root has nested lengths for the entire record,
    # the text container, two style lists and the final style subblock.
    start = root.index(bytes.fromhex("2c120000001c0d0000000100001f010f2c020000001101"))
    updated = bytearray(root)
    for offset in (0, 12, start + 1, start + 6, start + 17):
        length, = unpack_from("<I", root, offset)
        updated[offset:offset + 4] = pack("<I", length + 7)
    updated[start + 22:start + 23] = b"\x0asynthet"
    return page.replace(root, updated, 1)


def extended_run(page):
    """Append opaque bytes inside the fixture's single text item, outside its string."""
    root, = (record for record in records(page) if record[7] == 7)
    if root[26:28] != b"\x01\x0c":
        raise ValueError("Expected one text item")
    extra = b"unknown"
    end = 32 + unpack_from("<I", root, 28)[0]
    updated = bytearray(root)
    for offset in (0, 12, 17, 22, 28):
        length, = unpack_from("<I", root, offset)
        updated[offset:offset + 4] = pack("<I", length + len(extra))
    updated[end:end] = extra
    return page.replace(root, updated, 1)


def negative_archives(directory):
    with ZipFile(directory / "original.rmdoc") as source:
        changes = ["ink", "asset", "identity", "style", "run"]
        if (directory / "foto.png").exists():
            changes.extend(["missing", "binary", "moved"])
        for change in changes:
            with ZipFile(directory / f"{change}.zip", "x") as output:
                for member in source.infolist():
                    name = member.filename
                    data = source.read(member)
                    if name.endswith(".rm"):
                        if change == "ink":
                            blocks = list(rm.read_blocks(BytesIO(data)))
                            ink, = (b for b in blocks if isinstance(b, rm.SceneLineItemBlock))
                            ink.item.value.points[0].x += 10
                            data = encode(blocks)
                        elif change == "run":
                            data = extended_run(data)
                        elif change == "style":
                            data = extended_style(data)
                        elif change == "moved":
                            blocks = list(rm.read_blocks(BytesIO(data)))
                            image = next(b for b in blocks if isinstance(b, rm.SceneImageItemBlock))
                            for offset in range(0, 16, 4):
                                image.item.value.vertices[offset] += 10
                            data = encode(blocks)
                        elif change == "identity":
                            name = "new-page.rm"
                    if change == "asset" and name.endswith(".pagedata"):
                        data += b"changed"
                    if change == "missing" and name.endswith("/table.png"):
                        continue
                    if change == "binary" and name.endswith("/foto.png"):
                        data = data[:-1] + bytes([data[-1] ^ 1])
                    output.writestr(ZipInfo(name), data)


def verify(directory):
    negative_archives(directory)
    original = (directory / "original.rm").read_bytes()
    metadata = archive_members(directory / "original.rmdoc", original)
    images = (directory / "foto.png").exists()
    body = PROSE if images else BODY
    rest, baseline, initial = read_page(original)
    if initial != body:
        raise ValueError("Unexpected initial text projection")
    if images:
        from images import source_map
        mapping = source_map(directory, metadata)
    offset = BODY.index("Første")
    deleted = set(list(baseline)[offset:offset + len("Første")])
    for index, word in enumerate(("Midtre", "Tredje"), 1):
        data = (directory / f"java-{index}.rm").read_bytes()
        if archive_members(directory / f"java-{index}.rmdoc", data) != metadata:
            raise ValueError("Document, page identity or metadata changed")
        other, values, text = read_page(data)
        expected = body.replace("Første", word)
        check_scene(data, expected)
        if images:
            # Only the contiguous prose span is editable in this fixture.
            source = (directory / "source.md").read_bytes()
            start, end = mapping["prose"]
            restored = source[:start] + text.encode() + source[end:]
            if restored != (FRONTMATTER + BODY.replace("Første", word)).encode():
                raise ValueError("Lost authored Markdown during image projection")
        if other != rest or text != expected:
            raise ValueError("Unrelated blocks or text changed")
        for key, char in baseline.items():
            if values.get(key) != ("" if key in deleted else char):
                raise ValueError("Missing tombstone or changed character identity")
        new = [key for key in values if key not in baseline]
        if "".join(values[key] for key in new) != word:
            raise ValueError("Unexpected inserted characters")
        deleted.update(new)
        baseline = values
    if images:
        print("PASS: both placed images, PNG bytes and original Markdown survived both edits")
    print("PASS: independent reader confirmed text, tombstones, unchanged IDs and ink")


if __name__ == "__main__":
    verify(Path(sys.argv[1]))
