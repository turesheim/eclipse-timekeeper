"""Cross-check the packaged image writer with the pinned experimental rmscene reader."""

import argparse
from hashlib import sha256
from io import BytesIO
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
from uuid import UUID
from zipfile import ZipFile

from check_cloud import IMAGE_REVISION, IMAGE_SHA256, client, fixture, verify
from check_exports import compare


def check(directory, notebook='figures.rmdoc', markdown='source.md', mapping='mapping.json'):
    import rmscene as rm
    from rmscene.scene_items import Image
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
        decoded = '\n'.join(map(str, TextDocument.from_scene_item(tree.root_text).contents))
        if decoded != source.decode().replace('\r\n', '\n'):
            raise ValueError('Literal typed Markdown changed')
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
    print('PASS independent read of literal Markdown, two image objects, raster bytes, source ranges and placements')


def check_sequence(classes, directory, scratch):
    source = directory / 'source.md'
    expected = directory / 'second-edit.md'
    exports = [directory / name for name in ('figures.rmdoc', 'first-edit.rmdoc', 'second-edit.rmdoc')]
    for item in exports[1:]:
        check(directory, item.name, item.with_suffix('.md').name)
    if compare(classes, exports, source, expected) != 0:
        raise ValueError('Could not verify both typed edits')
    check(directory, 'inserted.rmdoc', 'inserted.md', 'inserted-mapping.json')
    shifted = json.loads((directory / 'mapping.json').read_bytes())
    for figure in shifted:
        figure['first'] += 1
        figure['last'] += 1
    if shifted != json.loads((directory / 'inserted-mapping.json').read_bytes()):
        raise ValueError('Insertion changed an anchor, image or placement')
    if compare(classes, [*exports, directory / 'inserted.rmdoc'], source, directory / 'inserted.md') != 0:
        raise ValueError('Could not verify the insertion above both graphics')
    check(directory, 'removed.rmdoc', 'second-edit.md')
    if compare(classes, [directory / 'inserted.rmdoc', directory / 'removed.rmdoc'],
               directory / 'inserted.md', expected) != 0:
        raise ValueError('Could not verify the explicit deletion above both graphics')
    if compare(classes, [directory / 'inserted.rmdoc', exports[-1]], directory / 'inserted.md', expected, quiet=True) != 1:
        raise ValueError('Accepted a stale notebook without a deletion record')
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


def check_mixed(classes, scratch, images, output):
    # Give each set its own document and page. Never reuse the persistent rig's notebook identity.
    directory = fixture(scratch, images.resolve(), fresh=True)
    output.mkdir(mode=0o700)
    exports = []
    for index, name in enumerate(('original', 'first-edit', 'second-edit')):
        archive = directory / (f'java-{index}.rmdoc' if index else 'original.rmdoc')
        text = directory / (f'typed-{index}.md' if index else 'typed.md')
        exports.append(output / f'{name}.rmdoc')
        shutil.copyfile(archive, exports[-1])
        expected = output / f'{name}.md'
        shutil.copyfile(text, expected)
        if index and compare(classes, exports, output / 'original.md', expected) != 0:
            raise ValueError('Could not verify the mixed notebook and both image placements')
    print('PASS mixed notebook, two successive prose edits, ink and placed images')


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
        classes = client(Path(work), args.distribution, ('FigureProbe.java', 'ExportCheck.java'))
        subprocess.run(['java', '-Djava.awt.headless=true', '-Xmx512m', '-cp', f'{classes}:{classes}/*',
                        'net.resheim.timekeeper.server.FigureProbe', args.output], timeout=60, check=True)
        check(args.output)
        check_sequence(classes, args.output, Path(work))
        if args.mixed:
            check_mixed(classes, Path(work), args.images, args.output / 'mixed')


if __name__ == '__main__':
    main()
