"""Rehearse a clean reMarkable rig, then optionally install a private persistent fixture."""

import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from urllib.request import urlopen
import venv

from check_cloud import IMAGE_REVISION, IMAGE_SHA256
from cloud_rig import RELEASE, ROOT, SERVER_SHA256, namespace, verify


HERE = Path(__file__).resolve().parent
IMAGES = f'https://codeload.github.com/ricklupton/rmscene/zip/{IMAGE_REVISION}'


def obtain(directory, offline):
    server, images = directory / 'rmfakecloud-x64', directory / 'images.zip'
    for path, url, digest in ((server, RELEASE, SERVER_SHA256), (images, IMAGES, IMAGE_SHA256)):
        if not offline:
            with urlopen(url, timeout=90) as response, path.open('xb') as out:
                if not response.url.startswith('https://'):
                    raise SystemExit('Expected HTTPS for fixture downloads')
                shutil.copyfileobj(response, out)
        if not path.is_file():
            raise SystemExit(f'Missing offline fixture {path.name}')
        verify(path, digest)
    return server, images


def environment(directory, work, offline):
    venv.EnvBuilder(with_pip=True).create(work / 'env')
    python = work / 'env/bin/python'
    pip = [python, '-I', '-m', 'pip', '--isolated', '--disable-pip-version-check', '--no-input', '--no-cache-dir']
    pinned = ['--no-deps', '--require-hashes', '--only-binary=:all:', '-r', HERE / 'requirements.txt']
    if not offline:
        subprocess.run([*pip, 'download', '--dest', directory, *pinned], check=True)
    subprocess.run([*pip, 'install', '--no-index', '--find-links', directory, *pinned], check=True)
    return python


def install(python, distribution, server, images):
    # An interrupted install or directory left by another run is never permission to seed.
    new = not ROOT.exists()
    subprocess.run([sys.executable, '-B', HERE / 'cloud_rig.py', 'install', '--rmfakecloud', server], check=True)
    check = [python, '-B', HERE / 'check_cloud.py', '--distribution', distribution]
    if new:
        subprocess.run([*check, '--seed', '--images', images], check=True)
    subprocess.run([*check, '--persistent'], check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--distribution', type=Path, required=True, help='Trusted server ZIP with adjacent .sha256')
    sources = parser.add_mutually_exclusive_group()
    sources.add_argument('--save-downloads', type=Path, help='New directory for the pinned wheels, image reader and server')
    sources.add_argument('--offline', type=Path, help='Use a previously saved set of downloads without network access')
    parser.add_argument('--application', action='store_true', help='Also run the packaged application with synthetic owners')
    parser.add_argument('--evidence', type=Path, help='Include the Chromium Desktop test in a new screenshot directory')
    parser.add_argument('--install', action='store_true', help='After rehearsal, install or restart the systemd user service')
    args = parser.parse_args()
    namespace()
    os.umask(0o077)
    distribution = args.distribution.resolve()
    checksum = distribution.with_suffix(distribution.suffix + '.sha256')
    if not distribution.is_file() or not checksum.is_file():
        parser.error('Provide a trusted distribution ZIP and its .sha256 file')
    fields = checksum.read_text().split()
    if not fields:
        parser.error('Empty distribution checksum')
    verify(distribution, fields[0])
    if args.evidence and args.evidence.exists():
        parser.error('--evidence needs a new directory')
    with tempfile.TemporaryDirectory(prefix='dv-setup-') as tmp:
        work = Path(tmp)
        downloads = (args.offline or args.save_downloads or work / 'downloads').resolve()
        if not args.offline:
            if downloads.exists():
                parser.error('--save-downloads needs a new directory')
            downloads.mkdir(mode=0o700)
        server, images = obtain(downloads, bool(args.offline))
        python = environment(downloads, work, bool(args.offline))
        inputs = ['--distribution', distribution, '--images', images]
        subprocess.run([python, '-B', HERE / 'check_figures.py', *inputs, '--output', work / 'figures'], check=True)
        extra = ['--application'] if args.application else []
        if args.evidence:
            extra.extend(['--evidence', args.evidence.resolve()])
        subprocess.run([python, '-B', HERE / 'check_rig.py', *inputs, '--rmfakecloud', server, *extra], check=True)
        if args.install:
            install(python, distribution, server, images)
        print('PASS clean installation and readback' if args.install else 'PASS clean rehearsal without installation')


if __name__ == '__main__':
    main()
