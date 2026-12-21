"""Synthetic image records for the optional, pinned rmscene PR #52 experiment."""

from hashlib import sha256
from io import BytesIO
import json
from uuid import UUID

import rmscene as rm
from rmscene import scene_items as scene

from probe import PHOTO, PROSE, TABLE, encode

# Fixed rectangles in page coordinates. No general reflow or anchoring claim.
ASSETS = {
    UUID("cb2c0803-1799-4ab4-a0bb-e27dddbbe3ec"): ("table.png", -400, 930, 320, 120),
    UUID("180df505-f003-4468-a03b-51f519845c81"): ("foto.png", -400, 1120, 400, 200),
}


def quad(x, y, width, height):
    return [x, y, 0, 0, x + width, y, 1, 0,
            x + width, y + height, 1, 1, x, y + height, 0, 1]


def add_images(page):
    blocks = list(rm.read_blocks(BytesIO(page)))
    stroke, = (b for b in blocks if isinstance(b, rm.SceneLineItemBlock))
    info = {}
    placements = []
    previous = stroke.item.item_id
    for index, (asset, (name, *rect)) in enumerate(ASSETS.items()):
        # Keep clear of the text and pen counters in PlainText and SceneProbe.
        counter = 600 + 10 * index
        stamp = rm.CrdtId(1, counter)
        info[asset] = scene.ImageInfo(rm.LwwValue(stamp, name), rm.LwwValue(stamp, b"\x11\x00"))
        item_id = rm.CrdtId(1, counter + 1)
        image = scene.Image(rm.LwwValue(item_id, asset.bytes_le), quad(*rect), item_id)
        item = rm.CrdtSequenceItem(item_id, previous, rm.CrdtId(0, 0), 0, image)
        placements.append(rm.SceneImageItemBlock(stroke.parent_id, item))
        previous = item_id
    return encode([*blocks, rm.SceneImageInfoBlock(info), *placements])


def check_images(page):
    tree = rm.read_tree(BytesIO(page))
    placed = [item for item in tree.walk() if isinstance(item, scene.Image)]
    expected = [(asset.bytes_le, name, quad(*rect)) for asset, (name, *rect) in ASSETS.items()]
    if [(item.uuid.value, item.filename, item.vertices) for item in placed] != expected:
        raise ValueError("Image identity, order, placement or texture coordinates changed")


def source_map(directory, members):
    """Private baseline for this fixture only. Never add it to the notebook."""
    source = (directory / "source.md").read_bytes()

    def span(text):
        raw = text.encode()
        if source.count(raw) != 1:
            raise ValueError("Ambiguous fixture source range")
        start = source.index(raw)
        return [start, start + len(raw)]

    mapping = {"source_sha256": sha256(source).hexdigest(), "prose": span(PROSE), "images": {}}
    for asset, (name, *rect) in ASSETS.items():
        member, = (path for path in members if path.endswith("/" + name))
        mapping["images"][str(asset)] = {
            "source": span(TABLE if name == "table.png" else PHOTO),
            "member": member,
            "sha256": sha256(members[member]).hexdigest(),
            "vertices": quad(*rect),
        }
    (directory / "baseline.json").write_bytes(json.dumps(mapping, indent=2).encode())
    return mapping
