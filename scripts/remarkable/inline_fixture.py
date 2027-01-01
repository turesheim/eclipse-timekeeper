"""Disposable one-page reflow experiment. Never used by the sync writer or on a personal archive."""

from dataclasses import replace
from io import BytesIO
import json
from struct import unpack_from
from uuid import uuid4
from zipfile import ZipFile

import rmscene as rm
from rmscene import scene_items as scene
from rmscene.text import TextDocument

from audit import HEADER, records
from images import quad
from probe import arrow_edits, encode

CAPTIONS = ('1. Distance table', '2. Route', '3. Ferry message', '4. Colour key')
TEXT = ('# Fjord guide 🫐\n\nFørste stopp.\n- [ ] Add the **map** to [[Trip log]].\n\n'
        '```python\nif rain:\n    wait()\n```\n\n'
        + ''.join('## ' + label + '\n' * 8 for label in CAPTIONS) + 'FINISH').encode()
END = rm.CrdtId(0, 0)


def anchors(text):
    paragraphs = TextDocument.from_scene_item(text).contents
    lines = list(map(str, paragraphs))
    if lines[0] != 'Fjord guide 🫐' or lines[-1] != 'FINISH':
        raise ValueError('Incomplete scrolling text')
    result = []
    for label in CAPTIONS:
        index = lines.index(label) + 1
        if lines[index] or paragraphs[index].start_id == END:
            raise ValueError('Expected a blank paragraph after the caption')
        result.append(paragraphs[index].start_id)
    return result


def pictures(directory):
    # Only the other kit fixtures supply image bytes. Use the first unmarked sequence.
    with ZipFile(directory / 'diagrams.rmdoc') as book:
        content, = (name for name in book.namelist() if name.endswith('.content'))
        page = json.loads(book.read(content))['cPages']['pages'][3]['id']
        image, = (name for name in book.namelist() if name.endswith('.png') and f'/{page}/' in name)
        sequence = book.read(image)
    with ZipFile(directory / 'mixed/original.rmdoc') as book:
        photo, = (name for name in book.namelist() if name.endswith('/foto.png'))
        page, = (name for name in book.namelist() if name.endswith('.rm'))
        pen, = (b for b in rm.read_blocks(BytesIO(book.read(page))) if isinstance(b, rm.SceneLineItemBlock))
        return [(directory / 'table.png').read_bytes(), (directory / 'flowchart.png').read_bytes(),
                sequence, book.read(photo)], pen


def build(scratch, directory):
    with ZipFile(scratch / 'captions.rmdoc') as book:
        files = {name: book.read(name) for name in book.namelist()}
    page, = (name for name in files if name.endswith('.rm'))
    original = files[page]
    blocks = list(rm.read_blocks(BytesIO(original)))
    layer, = (b.item.value for b in blocks if isinstance(b, rm.SceneGroupItemBlock))
    text, = (b.value for b in blocks if isinstance(b, rm.RootTextBlock))
    # Keep the packaged writer's short text and style counters below the new ones.
    if len(TEXT) > 500 or layer != rm.CrdtId(0, 11):
        raise ValueError('Unexpected synthetic text page')
    images, pen = pictures(directory)
    trees, groups, links, items, info = [], [], [], [], {}
    previous = END
    for index, (anchor, png) in enumerate(zip(anchors(text), images, strict=True)):
        def stamp(offset):
            return rm.CrdtId(1, 1000 + index * 16 + offset)

        group = scene.Group(stamp(0), anchor_id=rm.LwwValue(stamp(1), anchor),
                            anchor_type=rm.LwwValue(stamp(2), 2), anchor_threshold=rm.LwwValue(stamp(3), 35.75),
                            anchor_origin_x=rm.LwwValue(stamp(4), text.pos_x))
        trees.append(rm.SceneTreeBlock(group.node_id, END, True, layer))
        groups.append(rm.TreeNodeBlock(group))
        link = rm.CrdtSequenceItem(stamp(5), previous, END, 0, group.node_id)
        links.append(rm.SceneGroupItemBlock(layer, link))
        previous = link.item_id

        asset = uuid4()
        name = f'{asset}.png'
        files[page.removesuffix('.rm') + '/' + name] = png
        info[asset] = scene.ImageInfo(rm.LwwValue(stamp(6), name), rm.LwwValue(stamp(7), b'\x11\x00'))
        width, height = unpack_from('>II', png, 16)
        scale = min(1, 640 / width, 260 / height)
        vertices = quad(0, 80, width * scale, height * scale)
        image = scene.Image(rm.LwwValue(stamp(8), asset.bytes_le), vertices, stamp(8))
        item = rm.CrdtSequenceItem(stamp(8), END, END, 0, image)
        items.append(rm.SceneImageItemBlock(group.node_id, item))
        if index == 1:
            _, _, arrow = next(arrow_edits(pen, item.item_id, (width * scale / 2, 10), (0, 0)))
            items.append(replace(arrow, parent_id=group.node_id, item=replace(arrow.item, item_id=stamp(9))))

    # Retain the packaged writer's exact text, history and paragraph style bytes.
    raw = list(records(original))
    start = next(i for i, block in enumerate(raw) if block[7] == 1)
    files[page] = (HEADER + b''.join(raw[:start]) + encode([rm.SceneImageInfoBlock(info)])[len(HEADER):]
                   + raw[start] + encode(trees)[len(HEADER):] + b''.join(raw[start + 1:])
                   + encode([*groups, *links, *items])[len(HEADER):])
    path = directory / 'inline.rmdoc'
    with ZipFile(path, 'x') as output:
        for name, data in files.items():
            output.writestr(name, data)
    (directory / 'inline.md').write_bytes(TEXT)
    with ZipFile(path) as book:
        tree = rm.read_tree(BytesIO(book.read(page)))
        placed = [item for item in tree.walk() if isinstance(item, scene.Image)]
        if [book.read(page[:-3] + '/' + item.filename) for item in placed] != images:
            raise ValueError('Missing or reordered inline image')
        for index, (link, anchor) in enumerate(zip(links, anchors(tree.root_text), strict=True)):
            node = tree[link.item.value]
            if node.anchor_id.value != anchor or node.anchor_type.value != 2:
                raise ValueError('Changed caption anchor')
            expected = [scene.Image, scene.Line] if index == 1 else [scene.Image]
            if [type(item) for item in node.children.values()] != expected:
                raise ValueError('Changed grouping of ink or images')
    return path


def observation(path, output, *, retarget=False, adjacent=False):
    """Produce a temporary peer edit. Keep all four crops and the complete stroke unchanged."""
    with ZipFile(path) as book:
        page, = (name for name in book.namelist() if name.endswith('.rm'))
        original = book.read(page)
        blocks = list(rm.read_blocks(BytesIO(original)))
        if encode(blocks) != original:
            raise ValueError('Cannot isolate a change to the guide')
        text, = (b.value for b in blocks if isinstance(b, rm.RootTextBlock))
        route = anchors(text)[1]
        if retarget:
            group, = (b.group for b in blocks if isinstance(b, rm.TreeNodeBlock)
                      and b.group.anchor_id and b.group.anchor_id.value == route)
            group.anchor_id = rm.LwwValue(rm.CrdtId(1, 1100), anchors(text)[2])
        else:
            # Delete one of two identical empty paragraphs using its native newline ID.
            runs = list(text.items.sequence_items())
            run = runs[-1]
            start = route.part2 + int(adjacent)
            offset = start - run.item_id.part2
            if run.item_id.part1 != route.part1 or offset < 1 or run.value[offset:offset + 2] != '\n\n':
                raise ValueError('Unexpected paragraphs under the route caption')
            before, removed, after = (rm.CrdtId(route.part1, start + shift) for shift in (-1, 0, 1))
            text.items = rm.CrdtSequence([
                *runs[:-1], replace(run, value=run.value[:offset], right_id=removed),
                rm.CrdtSequenceItem(removed, before, after, 1, ''),
                replace(run, item_id=after, left_id=removed, value=run.value[offset + 1:]),
            ])
            info, = (b for b in blocks if isinstance(b, rm.PageInfoBlock))
            info.text_chars_count -= 1
            info.text_lines_count -= 1
        with ZipFile(output, 'x') as revised:
            for name in book.namelist():
                revised.writestr(name, encode(blocks) if name == page else book.read(name))
