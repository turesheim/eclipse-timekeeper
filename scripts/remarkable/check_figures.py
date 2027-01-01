"""Cross-check the packaged image writer with the pinned experimental rmscene reader."""

import argparse
from contextlib import redirect_stdout
from dataclasses import replace
from hashlib import sha256
from io import BytesIO, StringIO
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
from uuid import UUID
from zipfile import ZipFile
from zlib import crc32

from check_cloud import IMAGE_REVISION, IMAGE_SHA256, client, fixture, verify
from check_exports import compare
from check_mixed_edits import check_mixed_edits


def check(directory, notebook='figures.rmdoc', markdown='source.md', mapping='mapping.json'):
    import rmscene as rm
    from rmscene.scene_items import Image, ParagraphStyle
    from rmscene.text import TextDocument

    source = (directory / markdown).read_bytes().split(b'---\r\n', 2)[2]
    figures = json.loads((directory / mapping).read_bytes())
    if [figure['kind'] for figure in figures] != ['TABLE', 'FLOWCHART']:
        raise ValueError('Missing table or Mermaid flowchart')
    with ZipFile(directory / notebook) as archive:
        content, = (name for name in archive.namelist() if name.endswith('.content'))
        prefix = content.removesuffix('.content') + '/'
        manifest = json.loads(archive.read(content))
        text, *pages = manifest['cPages']['pages']
        if len(pages) != 2 or manifest['pageCount'] != 3:
            raise ValueError('Unexpected page count')
        tree = rm.read_tree(BytesIO(archive.read(prefix + text['id'] + '.rm')))
        paragraphs = TextDocument.from_scene_item(tree.root_text).contents
        decoded = '\n'.join(map(str, paragraphs))
        # These fixtures have one empty Markdown row between blocks and none inside the fences.
        if (decoded != source.decode().replace('\r\n', '\n').replace('\n\n', '\n').removeprefix('# ')
                or paragraphs[0].style.value != ParagraphStyle.HEADING):
            raise ValueError('Native heading or literal diagram source changed')
        for page, figure in zip(pages, figures, strict=True):
            stem = prefix + page['id']
            data = archive.read(stem + '.rm')
            block = b'\r\n'.join(source.split(b'\r\n')[figure['first']:figure['last'] + 1])
            if (page['id'] != figure['page'] or sha256(data).hexdigest() != figure['sceneHash']
                    or sha256(block).hexdigest() != figure['sourceHash']):
                raise ValueError('Wrong source range or graphic page')
            drawing = rm.read_tree(BytesIO(data))
            image, = (item for item in drawing.walk() if isinstance(item, Image))
            if (drawing.root_text is not None or image.uuid.value != UUID(figure['asset']).bytes_le
                    or image.filename != figure['asset'] + '.png'):
                raise ValueError('Image identity changed')
            png = archive.read(stem + '/' + image.filename)
            if not png.startswith(b'\x89PNG\r\n\x1a\n') or sha256(png).hexdigest() != figure['imageHash']:
                raise ValueError('Changed image bytes')
            width, height = (int.from_bytes(png[n:n + 4], 'big') for n in (16, 20))
            scale = min(1, 936 / width, 1280 / height)
            x, y = width * scale / 2, 180 + height * scale
            expected = [-x, 180, 0, 0, x, 180, 1, 0, x, y, 1, 1, -x, y, 0, 1]
            if any(abs(a - b) > 0.001 for a, b in zip(image.vertices, expected, strict=True)):
                raise ValueError('Image placement differs from expected quad')
    print('PASS independent read of native heading, diagram source, two image objects, raster bytes, source ranges and placements')


def check_diagrams(classes, directory, scratch):
    """Cross-check the packaged writer and the independent pen records in the device kit."""
    import rmscene as rm
    from rmscene.scene_items import Image, Line
    from rmscene.text import TextDocument

    body = (directory / 'diagrams.md').read_bytes().split(b'---\r\n', 2)[2]
    with ZipFile(directory / 'diagrams.rmdoc') as clean, ZipFile(directory / 'diagrams-marked.rmdoc') as marked:
        content, = (name for name in clean.namelist() if name.endswith('.content'))
        pages = json.loads(clean.read(content))['cPages']['pages']
        prefix = content.removesuffix('.content') + '/'
        text, *pictures = (prefix + page['id'] for page in pages)
        tree = rm.read_tree(BytesIO(clean.read(text + '.rm')))
        paragraphs = TextDocument.from_scene_item(tree.root_text).contents
        expected = body.decode().replace('\r\n', '\n').replace('\n\n', '\n').removeprefix('# ')
        if '\n'.join(map(str, paragraphs)) != expected:
            raise ValueError('Diagram source or surrounding text changed')
        changed = {page + '.rm' for page in pictures[1::2]}
        if (set(clean.namelist()) != set(marked.namelist())
                or {key for key in clean.namelist() if clean.read(key) != marked.read(key)} != changed):
            raise ValueError('An edit affected a different page or asset')
        assets, rasters = set(), []
        for page in pictures:
            member = page + '.rm'
            before, after = clean.read(member), marked.read(member)
            if not after.startswith(before):
                raise ValueError('Pen addition changed a placement or earlier record')
            items = list(rm.read_tree(BytesIO(after)).walk())
            image, = (item for item in items if isinstance(item, Image))
            assets.add(image.uuid.value)
            rasters.append(clean.read(page + '/' + image.filename))
            pens = [item for item in items if isinstance(item, Line)]
            if len(pens) != int(member in changed):
                raise ValueError('The arrow is on the wrong copy')
        if len(assets) != 4 or rasters[::2] != rasters[1::2] or rasters[0] == rasters[2]:
            raise ValueError('Expected two pairs of identical rasters with four distinct placements')
    print('PASS independent diagram readback, four identities and pen marks only on the second copies')
    check_marked_copy(classes, directory, scratch, pictures[1])


def check_marked_copy(classes, directory, scratch, page):
    """Exercise the device comparison on one marked copy without creating more import candidates."""
    import rmscene as rm
    from probe import encode

    initial = directory / 'diagrams.rmdoc'
    marked = directory / 'diagrams-marked.rmdoc'
    moved = scratch / 'moved-copy.rmdoc'
    revised = scratch / 'revised-copy.rmdoc'
    member = page + '.rm'
    with ZipFile(marked) as book:
        image, = (name for name in book.namelist() if name.startswith(page + '/') and name.endswith('.png'))
        old, new = book.read(image), (scratch / 'dashed.png').read_bytes()
        if old == new or old[16:24] != new[16:24]:
            raise ValueError('Expected two different flowcharts with identical PNG dimensions')
        scene = book.read(member)
        blocks = list(rm.read_blocks(BytesIO(scene)))
        if encode(blocks) != scene:
            raise ValueError('Cannot isolate the marked placement')
        picture, = (block for block in blocks if isinstance(block, rm.SceneImageItemBlock))
        vertices = picture.item.value.vertices
        vertices[::4] = [x + 50 for x in vertices[::4]]
        shifted = encode(blocks)
        with ZipFile(moved, 'x') as first, ZipFile(revised, 'x') as second:
            for name in book.namelist():
                data = shifted if name == member else book.read(name)
                first.writestr(name, data)
                second.writestr(name, new if name == image else data)

    source = directory / 'diagrams.md'
    output = StringIO()
    with redirect_stdout(output):
        status = compare(classes, [initial, marked, moved, revised], source, steps=[source] * 3)
    report = output.getvalue()
    pages = [line for line in report.splitlines() if line.startswith('Compared page ')]
    if status != 2 or len(pages) != 12 or page in report or image in report:
        raise ValueError('Expected a private page comparison and layout review')
    for index, line in enumerate(pages):
        step, offset = divmod(index, 4)
        number = offset + 2
        if (not line.startswith(f'Compared page {number}.') or 'Items unchanged. Assets unchanged.' not in line
                or ('Stroke records changed.' in line) != (step == 0 and number in (3, 5))
                or ('Geometry changed.' in line) != (step == 1 and number == 3)
                or ('PNG files changed.' in line) != (step == 2 and number == 3)):
            raise ValueError('Changed the wrong diagram, annotation, placement or file')
    print('PASS isolated pen edits on pages 3 and 5, then movement and a same-size replacement only on page 3')


def check_trail(directory):
    import rmscene as rm
    from rmscene.scene_items import ParagraphStyle as Style
    from rmscene.text import TextDocument

    with ZipFile(directory / 'trail.rmdoc') as archive:
        content, = (name for name in archive.namelist() if name.endswith('.content'))
        page, = json.loads(archive.read(content))['cPages']['pages']
        scene = content.removesuffix('.content') + '/' + page['id'] + '.rm'
        root = rm.read_tree(BytesIO(archive.read(scene))).root_text
    # A reader can reconstruct the full string even when a reMarkable client shows only the tail.
    # Every item on this fresh page must be insertable at the instant its author creates it.
    for item in root.items.sequence_items():
        for origin in (item.left_id, item.right_id):
            if origin.part1 == item.item_id.part1 and origin.part2 >= item.item_id.part2:
                raise ValueError('Text refers to a future item on the scrolling page')
    paragraphs = TextDocument.from_scene_item(root).contents
    expected = []
    source = (directory / 'trail.md').read_text(encoding='utf-8').splitlines()
    for index, line in enumerate(source):
        # This sample spaces groups of four points inside each list. Keep those intentional blanks.
        if not line and not (source[index - 1].startswith('- ') and source[index + 1].startswith('- ')):
            continue
        for prefix in ('# ', '## ', '- [ ] ', '- [x] ', '- '):
            if line.startswith(prefix):
                line = line.removeprefix(prefix)
                break
        expected.append(line.replace('*', ''))
    if len('\n'.join(expected)) <= 32768 or list(map(str, paragraphs)) != expected:
        raise ValueError('Incomplete text on the scrolling page')
    styles = [paragraph.style.value for paragraph in paragraphs]
    if styles.count(Style.CHECKBOX) != 13 or styles.count(Style.CHECKBOX_CHECKED) != 13:
        raise ValueError('Missing tasks on the scrolling page')
    for word, prop, value in [('before sunrise', 'font-weight', 'bold'), ('one path', 'font-style', 'italic')]:
        if sum(str(run) == word and run.properties[prop] == value
               for paragraph in paragraphs for run in paragraph.contents) != 13:
            raise ValueError('Missing emphasis on the scrolling page')
    print('PASS independent read of every paragraph, all 13 sections, emphasis and 26 tasks on one scrolling page')


def check_checklist(directory):
    import rmscene as rm
    from rmscene.scene_items import ParagraphStyle as Style
    from rmscene.text import TextDocument

    before = None
    for name, colour in [('checklist', 'blue'), ('checked', 'blue'), ('checked-prefix', 'light blue'),
                         ('checked-suffix', 'light blue 🫐'), ('checked-undo', 'light blue')]:
        first = Style.CHECKBOX if name == 'checklist' else Style.CHECKBOX_CHECKED
        with ZipFile(directory / (name + '.rmdoc')) as archive:
            content, = (path for path in archive.namelist() if path.endswith('.content'))
            prefix = content.removesuffix('.content') + '/'
            text, table, route = json.loads(archive.read(content))['cPages']['pages']
            scene = prefix + text['id'] + '.rm'
            tree = rm.read_tree(BytesIO(archive.read(scene)))
            paragraphs = TextDocument.from_scene_item(tree.root_text).contents
            if list(map(str, paragraphs)) != ['Fieldwork 🐦', 'Departure', f'Pack the {colour} bag',
                    'Ask Ada about weather', 'Compare field notes (https://example.org/guide)',
                    'Check distances table.png', 'Route']:
                raise ValueError('Unexpected checklist text')
            if [line.style.value for line in paragraphs] != [Style.HEADING, Style.BOLD, first,
                    Style.CHECKBOX_CHECKED, Style.BULLET, Style.CHECKBOX, Style.PLAIN]:
                raise ValueError('Missing or misplaced native paragraph styles')
            runs = {str(run): run.properties for line in paragraphs for run in line.contents}
            bold = ''.join(str(run) for run in paragraphs[2].contents if run.properties['font-weight'] == 'bold')
            if (bold != colour or runs['weather']['font-weight'] != 'bold'
                    or runs['Ada']['font-style'] != 'italic' or runs[' bag']['font-weight'] != 'normal'):
                raise ValueError('Unexpected inline formatting')
            for page, expected in [(table, 'table.png'), (route, 'flowchart.png')]:
                image, = (path for path in archive.namelist()
                          if path.startswith(prefix + page['id'] + '/') and path.endswith('.png'))
                if archive.read(image) != (directory / expected).read_bytes():
                    raise ValueError('Wrong image or changed attachment bytes')
            fixed = ([line.start_id for line in paragraphs],
                     {path: archive.read(path) for path in archive.namelist() if path != scene})
            if before is not None and fixed != before:
                raise ValueError('Checklist edit changed paragraph identity or another member')
            before = fixed
    print('PASS native checkboxes, headings, bullet, bold prefix, suffix and undo, italic, protected links and pictures')


def check_image_changes(classes, notebook, source, scratch):
    import rmscene as rm
    from probe import encode

    def revision(stem, member, replacement, *, previews, placements, files, live=2):
        revised = scratch / f'{stem}.rmdoc'
        with ZipFile(notebook) as original, ZipFile(revised, 'x') as target:
            for name in original.namelist():
                target.writestr(name, replacement if name == member else original.read(name))
        output = StringIO()
        with redirect_stdout(output):
            status = compare(classes, [notebook, revised], source, source)
        report = output.getvalue()
        counts = f'on existing pages. Before 2. After {live}. Pages changed'
        if (status != 2 or member in report or f'Pages with changed previews {previews}.' not in report
                or f'Compared live image placements {counts} {placements}.' not in report
                or f'Compared linked PNG files {counts} {files}.' not in report):
            raise ValueError(f'Incorrect image diagnostics for {stem}')

    with ZipFile(notebook) as original:
        image = next(name for name in original.namelist() if name.endswith('.png'))
        page = image.rsplit('/', 1)[0] + '.rm'
        png, data = original.read(image), original.read(page)
    # A valid PNG text chunk changes the linked bytes without changing a single pixel.
    chunk = b'tEXtComment\x00Synthetic'
    extra = struct.pack('>I', len(chunk) - 4) + chunk + struct.pack('>I', crc32(chunk))
    revision('png-metadata', image, png[:-12] + extra + png[-12:], previews=0, placements=0, files=1)
    blocks = list(rm.read_blocks(BytesIO(data)))
    if encode(blocks) != data:
        raise ValueError('Cannot isolate the placement change')
    placement, = (block for block in blocks if isinstance(block, rm.SceneImageItemBlock))
    vertices = placement.item.value.vertices
    original_x = vertices[::4]
    # Translating a standalone image leaves the cropped preview identical.
    vertices[::4] = [x + 50 for x in original_x]
    revision('move', page, encode(blocks), previews=0, placements=1, files=0)
    vertices[::4] = [x / 2 for x in original_x]
    revision('resize', page, encode(blocks), previews=1, placements=1, files=0)
    placement.item = replace(placement.item, deleted_length=1, value=None)
    revision('erase', page, encode(blocks), previews=1, placements=1, files=1, live=1)
    print('PASS linked PNG bytes, movement, resizing and removal distinguished from preview changes')


def check_sequence(classes, directory, scratch):
    source = directory / 'source.md'
    expected = directory / 'second-edit.md'
    exports = [directory / name for name in ('figures.rmdoc', 'first-edit.rmdoc', 'second-edit.rmdoc')]
    for item in exports[1:]:
        check(directory, item.name, item.with_suffix('.md').name)
    check(directory, 'inserted.rmdoc', 'inserted.md', 'inserted-mapping.json')
    shifted = json.loads((directory / 'mapping.json').read_bytes())
    for figure in shifted:
        figure['first'] += 1
        figure['last'] += 1
    if shifted != json.loads((directory / 'inserted-mapping.json').read_bytes()):
        raise ValueError('Insertion changed an anchor, image or placement')
    inserted = [*exports, directory / 'inserted.rmdoc']
    check(directory, 'removed.rmdoc', 'second-edit.md')
    removed = directory / 'removed.rmdoc'
    steps = [directory / 'first-edit.md', expected, directory / 'inserted.md', expected]
    if compare(classes, [*inserted, removed], source, steps=steps) != 0:
        raise ValueError('Could not verify both edits, insertion and deletion above both graphics')
    # The last text still matches when the insertion is missing. The third observation must catch it.
    if compare(classes, [*exports, exports[-1], removed], source, steps=steps, quiet=True) != 1:
        raise ValueError('Accepted a missing insertion before a matching final text')
    if compare(classes, [*inserted, exports[-1]], source, steps=steps, quiet=True) != 1:
        raise ValueError('Accepted a stale notebook without a deletion record')
    print('PASS missing insertion and stale deletion rejected despite matching final text')
    if compare(classes, exports, source, source, quiet=True) != 1:
        raise ValueError('Accepted the wrong final Markdown')
    # The visible content and PNGs have not changed. A new opaque member still needs review.
    revised = scratch / 'unmapped.rmdoc'
    with ZipFile(exports[-1]) as original, ZipFile(revised, 'x') as target:
        for name in original.namelist():
            target.writestr(name, original.read(name))
        manifest, = (name for name in original.namelist() if name.endswith('.content'))
        target.writestr(manifest.removesuffix('.content') + '/opaque.bin', b'fixture')
    if compare(classes, [*exports, revised], source, expected, quiet=True) != 2:
        raise ValueError('Missed an unmapped archive change')
    # A page-level metadata record is invisible to both the text reader and panel renderer.
    changed_scene = scratch / 'metadata.rmdoc'
    with ZipFile(exports[-1]) as original, ZipFile(changed_scene, 'x') as target:
        for name in original.namelist():
            data = original.read(name)
            if name.endswith('.rm'):
                data += struct.pack('<II', 1, 0x0d010000) + b'x'
            target.writestr(name, data)
    if compare(classes, [exports[-1], changed_scene], expected, expected, quiet=True) != 2:
        raise ValueError('Missed an opaque scene change')
    print('PASS wrong final source rejected and hidden member and scene changes flagged for review')
    check_image_changes(classes, exports[-1], expected, scratch)


def ink_fixture(directory):
    import rmscene as rm
    from probe import encode, mixed_scene, pen_edits

    # Start with the check mark alone, so new strokes refer to it rather than a removed image.
    blocks = [b for b in rm.read_blocks(BytesIO(mixed_scene(''))) if not isinstance(b, rm.RootTextBlock)]
    info, = (b for b in blocks if isinstance(b, rm.PageInfoBlock))
    info.text_chars_count = info.text_lines_count = 0
    drawing = directory / 'ink'
    drawing.mkdir()
    original = encode(blocks)
    (drawing / 'original.rm').write_bytes(original)
    pen_edits(drawing, original)
    cleared = list(rm.read_blocks(BytesIO((drawing / 'pen-erased.rm').read_bytes())))
    last, = (b for b in cleared if isinstance(b, rm.SceneLineItemBlock) and b.item.value is not None)
    last.item = replace(last.item, deleted_length=1, value=None)
    (drawing / 'cleared.rm').write_bytes(encode(cleared))
    with ZipFile(directory / 'original.rmdoc') as template:
        page, = (name for name in template.namelist() if name.endswith('.rm'))
        files = {name: template.read(name) for name in template.namelist()
                 if name.endswith(('.metadata', '.content', '.pagedata'))}
    exports = []
    for stage in ('original', 'pen-added', 'pen-moved', 'pen-erased', 'cleared'):
        exports.append(drawing / f'{stage}.rmdoc')
        with ZipFile(exports[-1], 'x') as target:
            for name, content in files.items():
                target.writestr(name, content)
            target.writestr(page, (drawing / f'{stage}.rm').read_bytes())
    return exports


def check_ink(classes, directory):
    exports = ink_fixture(directory)
    if compare(classes, [exports[0], exports[0]], ink_only=True, quiet=True) != 0:
        raise ValueError('An unchanged ink page should pass')
    report = StringIO()
    with redirect_stdout(report):
        result = compare(classes, exports, ink_only=True)
    expected = ['Step 1. Visible strokes before 1. After 2.', 'Step 2. Visible strokes before 2. After 2.',
                'Step 3. Visible strokes before 2. After 1.', 'Step 4. Visible strokes before 1. After 0.']
    if result != 2 or [line for line in report.getvalue().splitlines() if line.startswith('Step ')] != expected:
        raise ValueError('Missing ink movement, erasure or review')
    # After removing the arrow the image looks identical, but the new deletion records remain.
    report = StringIO()
    with redirect_stdout(report):
        result = compare(classes, [exports[0], exports[3]], ink_only=True)
    if result != 2 or 'Pages with changed previews 0. Pages with other scene changes 1.' not in report.getvalue():
        raise ValueError('The same preview hid a changed pen history')
    if compare(classes, [exports[0], directory / 'original.rmdoc'], ink_only=True, quiet=True) != 1:
        raise ValueError('Accepted mixed content as ink alone')
    if compare(classes, [exports[-1], exports[0]], ink_only=True, quiet=True) != 1:
        raise ValueError('Accepted an empty baseline without a visible stroke')
    print('PASS ink-only movement, erasure and changed history with an identical preview')


def check_mixed_page(archive, word):
    import rmscene as rm
    from rmscene.scene_items import Line, ParagraphStyle
    from rmscene.text import TextDocument
    from images import check_images
    from probe import POINTS

    with ZipFile(archive) as notebook:
        scene, = (name for name in notebook.namelist() if name.endswith('.rm'))
        page = notebook.read(scene)
    tree = rm.read_tree(BytesIO(page))
    paragraphs = TextDocument.from_scene_item(tree.root_text).contents
    if (list(map(str, paragraphs)) != ['Blåbær 🫐', f'{word} avsnitt.', 'Les [[Øya]] og tekst',
                                      '```python', 'print("æøå")', '```']
            or paragraphs[0].style.value != ParagraphStyle.HEADING
            or paragraphs[2].style.value != ParagraphStyle.CHECKBOX
            or not any(str(run) == 'tekst' and run.properties['font-weight'] == 'bold'
                       for run in paragraphs[2].contents)):
        raise ValueError('Missing native heading, checkbox or emphasis in the mixed notebook')
    stroke, = (item for item in tree.walk() if isinstance(item, Line))
    if [(point.x, point.y) for point in stroke.points] != POINTS:
        raise ValueError('The pen mark moved')
    check_images(page)


def check_inline_anchors(classes, inline, scratch):
    from inline_fixture import observation

    source = inline.with_suffix('.md')
    shorter = scratch / 'shorter.md'
    shorter.write_bytes(source.read_bytes().replace(b'2. Route\n\n', b'2. Route\n'))
    for case, expected in [('detached', 2), ('adjacent', 0), ('retargeted', 2)]:
        # Only the disposable peer needs the detached version. It is excluded from the device kit.
        changed = inline.with_name('inline-detached.rmdoc') if case == 'detached' else scratch / f'{case}.rmdoc'
        retarget = case == 'retargeted'
        observation(inline, changed, retarget=retarget, adjacent=case == 'adjacent')
        output = StringIO()
        with redirect_stdout(output):
            status = compare(classes, [inline, changed], source, source if retarget else shorter)
        report = output.getvalue()
        panels = [line for line in report.splitlines() if line.startswith('Compared panel ')]
        if (status != expected or len(panels) != 4 or 'Pages with changed previews 0.' not in report
                or 'Geometry unchanged. PNG files unchanged. Stroke records unchanged.' not in report
                or 'Final Markdown matched byte for byte.' not in report or 'Fjord' in report or str(changed) in report):
            raise ValueError(f'Incorrect inline comparison for {case}')
        for number, line in enumerate(panels, 1):
            route = number == 2
            if (not line.startswith(f'Compared panel {number} on page 1. Pictures 1. Strokes {int(route)}.')
                    or ('Text attachment changed.' in line) != (route and retarget)
                    or ('Text attachment lost.' in line) != (route and case == 'detached')
                    or ('Removed paragraph targets 1.' in line) != (route and case == 'detached')):
                raise ValueError(f'Incorrect inline association for {case}')
    print('PASS distinguished a lost route anchor, an adjacent blank line and a retargeted picture with identical crops')


def check_mixed(classes, scratch, images, output):
    # Give each set its own document and page. Never reuse the persistent rig's notebook identity.
    import inline_fixture
    directory = fixture(scratch, images.resolve(), fresh=True)
    (directory / 'inline.md').write_bytes(inline_fixture.TEXT)
    output.mkdir(mode=0o700)
    subprocess.run(['java', '-Djava.awt.headless=true', '-Xmx512m', '-cp', f'{classes}:{classes}/*',
                    'net.resheim.timekeeper.server.MixedFixture', directory, output], timeout=60, check=True)
    exports = [output / f'{name}.rmdoc' for name in ('original', 'first-edit', 'second-edit')]
    for export, word in zip(exports, ('Første', 'Midtre', 'Tredje'), strict=True):
        check_mixed_page(export, word)
    steps = [output / 'first-edit.md', output / 'second-edit.md']
    if compare(classes, exports, output / 'original.md', steps=steps) != 0:
        raise ValueError('Could not verify the mixed notebook and both image placements')
    check_mixed_edits(classes, exports[0])
    check_ink(classes, directory)
    print('PASS mixed notebook, native heading, checkbox, emphasis, two prose edits, ink and placed images')
    inline = inline_fixture.build(directory, output.parent)
    check_mixed_edits(classes, inline)
    check_inline_anchors(classes, inline, directory)
    print('PASS one scrolling text page, four separate anchored pictures, one pen mark and two held text proposals')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--distribution', type=Path, required=True)
    parser.add_argument('--images', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True, help='New directory for synthetic files')
    parser.add_argument('--mixed', action='store_true', help='Include a fresh mixed notebook and both checked edits')
    args = parser.parse_args()
    os.umask(0o077)
    verify(args.images, IMAGE_SHA256)
    sys.path.insert(0, str(args.images.resolve() / f'rmscene-{IMAGE_REVISION}' / 'src'))
    args.output.mkdir(mode=0o700)
    with tempfile.TemporaryDirectory() as work:
        from probe import diagram_records
        diagram_records(Path(work))
        classes = client(Path(work), args.distribution,
                         ('FigureProbe.java', 'DiagramProbe.java', 'ExportCheck.java', 'MixedEditCheck.java', 'MixedFixture.java'))
        subprocess.run(['java', '-Djava.awt.headless=true', '-Xmx512m', '-cp', f'{classes}:{classes}/*',
                        'net.resheim.timekeeper.server.FigureProbe', args.output, work], timeout=60, check=True)
        check(args.output)
        check_diagrams(classes, args.output, Path(work))
        check_checklist(args.output)
        check_trail(args.output)
        check_sequence(classes, args.output, Path(work))
        if args.mixed:
            check_mixed(classes, Path(work), args.images, args.output / 'mixed')


if __name__ == '__main__':
    main()
