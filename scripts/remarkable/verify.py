"""Independent decoding checks for the Java-generated synthetic edits."""

from io import BytesIO
from pathlib import Path
import sys
import json
from zipfile import ZipFile, ZipInfo

import rmscene as rm
from rmscene.text import TextDocument, expand_text_items

from probe import BODY, check_scene, encode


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
        if len(names) != 4 or set(names) != {
            content, document + ".metadata", document + ".pagedata", scene
        }:
            raise ValueError("Incomplete or duplicate archive members")
        if archive.read(scene) != expected or manifest["fileType"] != "notebook":
            raise ValueError("Archive does not contain the expected notebook page")
        return {name: archive.read(name) for name in names if name != scene}


def negative_archives(directory):
    with ZipFile(directory / "original.rmdoc") as source:
        for change in ("ink", "asset", "identity"):
            with ZipFile(directory / f"{change}.zip", "x") as output:
                for member in source.infolist():
                    name = member.filename
                    data = source.read(member)
                    if name.endswith(".rm"):
                        if change == "ink":
                            data = data[:-1] + bytes([data[-1] ^ 1])
                        elif change == "identity":
                            name = "new-page.rm"
                    if change == "asset" and name.endswith(".pagedata"):
                        data += b"changed"
                    output.writestr(ZipInfo(name), data)


def verify(directory):
    negative_archives(directory)
    original = (directory / "original.rm").read_bytes()
    metadata = archive_members(directory / "original.rmdoc", original)
    rest, baseline, _ = read_page(original)
    offset = BODY.index("Første")
    deleted = set(list(baseline)[offset:offset + len("Første")])
    for index, word in enumerate(("Andre", "Siste"), 1):
        data = (directory / f"java-{index}.rm").read_bytes()
        if archive_members(directory / f"java-{index}.rmdoc", data) != metadata:
            raise ValueError("Document, page identity or metadata changed")
        other, values, text = read_page(data)
        expected = BODY.replace("Første", word)
        check_scene(data, expected)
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
    print("PASS: independent reader confirmed text, tombstones, unchanged IDs and ink")


if __name__ == "__main__":
    verify(Path(sys.argv[1]))
