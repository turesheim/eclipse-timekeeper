"""Check the synthetic device kit with rmctl offline. Never send these temporary copies to a tablet."""

import argparse
from base64 import b64decode
from collections import Counter
from hashlib import sha256
import json
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
from xml.etree import ElementTree
from zipfile import BadZipFile, ZipFile

from cloud_rig import verify


# Full rmctl 1.5.3 Linux amd64 release. Keep PDFium beside the executable.
ARCHIVE_SHA256 = 'efe3432edcdaf70181d890a67ea299cfb0b69b7e8264709d40d9e2c04cc6496b'
SAMPLES = {'trail': 1, 'checklist': 3, 'checked': 3, 'diagrams': 5, 'diagrams-marked': 5, 'mixed/original': 1, 'inline': 1}


def renderer(archive, scratch):
    verify(archive, ARCHIVE_SHA256)
    binary = scratch / 'rmctl'
    with tarfile.open(archive, 'r:gz') as package:
        for name in ('rmctl', 'libpdfium.so'):
            with package.extractfile('./' + name) as source, (scratch / name).open('xb') as out:
                shutil.copyfileobj(source, out)
    binary.chmod(0o700)
    return binary


def prepare(source, destination):
    """rmctl rejects document/page/asset.png but resolves images by filename within a document."""
    with ZipFile(source) as book:
        names = book.namelist()
        if (len(names) > 128 or len(set(names)) != len(names)
                or sum(item.file_size for item in book.infolist()) > 16 * 1024 * 1024):
            raise ValueError('Unexpected synthetic archive')
        content, = (name for name in names if name.endswith('.content'))
        document = content.removesuffix('.content')
        pages = json.loads(book.read(content))['cPages']['pages']
        stems = [document + '/' + p['id'] for p in sorted(pages, key=lambda p: p['idx']['value'])]
        if (not 1 <= len(stems) <= 16 or len(stems) != len(set(stems))
                or any(stem + '.rm' not in names for stem in stems)):
            raise ValueError('Missing or repeated synthetic scene')
        pictures = {stem: [] for stem in stems}
        targets = {}
        for name in names:
            target = name
            if name.endswith('.png'):
                stem, _, leaf = name.rpartition('/')
                pictures[stem].append(sha256(book.read(name)).digest())
                target = document + '/' + leaf
            if target in targets:
                raise ValueError('Ambiguous image filename')
            targets[target] = name
        if not any(pictures.values()):
            shutil.copyfile(source, destination)
        else:
            # Do not extract archive paths or change any scene, manifest or attachment bytes.
            with ZipFile(destination, 'x') as copy:
                for target, original in targets.items():
                    copy.writestr(target, book.read(original))
    return list(pictures.values())


def check_svg(path, expected):
    images = []
    for element in ElementTree.parse(path).iter():
        for key, value in element.items():
            if key.endswith('href') and not value.startswith('#'):
                if not value.startswith('data:image/png;base64,'):
                    raise ValueError('Unexpected external resource')
                images.append(sha256(b64decode(value.split(',', 1)[1], validate=True)).digest())
    if Counter(images) != Counter(expected):
        raise ValueError('Rendered page lost, duplicated or changed a picture')


def render(binary, notebook, page, output, pictures):
    command = [binary, '--offline', '--json', 'render', notebook, '--paper', 'tablet',
               '--unreadable-pages', 'strict', '--page', str(page), '-o', output]
    if output.suffix == '.png':
        command.extend(['--scale', '0.5'])
    result = subprocess.run(command, check=True, timeout=60, capture_output=True, stdin=subprocess.DEVNULL,
                            env={'HOME': str(binary.parent), 'PATH': '/usr/bin:/bin', 'LANG': 'C.UTF-8'})
    report = json.loads(result.stdout)
    losses = ('skipped_blocks', 'refused_pages', 'links_dropped', 'unreadable_pages', 'missing_pages')
    if report['pages'] != 1 or any(report[field] != 0 for field in losses):
        raise ValueError('Incomplete rmctl render')
    if output.suffix == '.svg':
        check_svg(output, pictures)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--archive', type=Path, required=True, help='rmctl_1.5.3_linux_amd64.tar.gz')
    parser.add_argument('--exports', type=Path, required=True, help='Synthetic kit from provision_rig.py')
    parser.add_argument('--sample', type=Path, action='append', default=[],
                        help='Additional synthetic Dagsverk notebook, repeat for comparisons')
    parser.add_argument('--evidence', type=Path, required=True, help='New directory for screenshots')
    args = parser.parse_args()
    if args.evidence.exists() or args.evidence.is_symlink() or not args.evidence.parent.is_dir():
        parser.error('Choose a new evidence directory under an existing parent')
    stage = 'the renderer'
    try:
        with tempfile.TemporaryDirectory() as work:
            scratch = Path(work).resolve()
            binary = renderer(args.archive, scratch)
            checksums = (args.exports / 'SHA256SUMS').read_text(encoding='ascii').splitlines()
            samples = {name: args.exports / (name + '.rmdoc') for name in SAMPLES}
            samples.update((f'sample-{i}', path) for i, path in enumerate(args.sample, 1))
            for name, source in samples.items():
                stage = name
                label = Path(name).name
                notebook = scratch / (label + '.rmdoc')
                if name in SAMPLES and f'{sha256(source.read_bytes()).hexdigest()}  {name}.rmdoc' not in checksums:
                    raise SystemExit(f'Wrong export checksum for {name}')
                pages = prepare(source, notebook)
                if name in SAMPLES and SAMPLES[name] != len(pages):
                    raise ValueError('Unexpected number of pages')
                # Direct PNG avoids millions of glyph coordinates on the single scrolling page.
                suffix = 'svg' if any(pages) else 'png'
                for i, pictures in enumerate(pages, 1):
                    stage = f'{name} page {i}'
                    render(binary, notebook, i, scratch / f'{label}-{i}.{suffix}', pictures)
                print(f'PASS rmctl 1.5.3 rendered {name} (pages {len(pages)}, pictures {sum(map(len, pages))})', flush=True)
            stage = 'visible content and screenshot comparisons'
            script = Path(__file__).with_suffix('.mjs')
            subprocess.run(['node', script, scratch], check=True, timeout=120)
            args.evidence.mkdir(mode=0o700)
            for image in sorted((scratch / 'views').glob('*.png')):
                shutil.copyfile(image, args.evidence / image.name)
    except (OSError, BadZipFile, ValueError, KeyError, ElementTree.ParseError, subprocess.SubprocessError):
        raise SystemExit(f'Failed while checking {stage}. See the rmctl section in REMARKABLE-RIG.md.') from None


if __name__ == '__main__':
    main()
