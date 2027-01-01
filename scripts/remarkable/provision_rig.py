"""Rehearse a clean reMarkable rig, then optionally install a private persistent fixture."""

import argparse
from hashlib import sha256
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from urllib.request import urlopen
import venv

from check_cloud import IMAGE_REVISION, IMAGE_SHA256
from cloud_rig import (PYTHON, RELEASE, ROOT, SERVER_SHA256, check_user_manager, distribution_digest,
                       namespace, verify, verify_upgrade)
from postgres_rig import check_desktop, launcher


HERE = Path(__file__).resolve().parent
IMAGES = f'https://codeload.github.com/ricklupton/rmscene/zip/{IMAGE_REVISION}'
SAMPLES = (
    'figures.rmdoc', 'source.md', 'mapping.json', 'table.png', 'flowchart.png',
    'checklist.rmdoc', 'checklist.md', 'checked.rmdoc', 'checked.md',
    'trail.rmdoc', 'trail.md',
    'diagrams.rmdoc', 'diagrams-marked.rmdoc', 'diagrams.md',
    'inline.rmdoc', 'inline.md',
    'first-edit.rmdoc', 'first-edit.md', 'second-edit.rmdoc', 'second-edit.md',
    'inserted.rmdoc', 'inserted.md', 'inserted-mapping.json', 'removed.rmdoc',
    'mixed/original.rmdoc', 'mixed/original.md', 'mixed/first-edit.rmdoc', 'mixed/first-edit.md',
    'mixed/second-edit.rmdoc', 'mixed/second-edit.md',
)


def save_exports(generated, destination, digest):
    # Never copy the working directory. It also holds disposable server state and client credentials.
    files = {}
    for name in SAMPLES:
        source = generated / name
        if source.resolve() != generated.resolve() / name or not source.is_file():
            raise SystemExit('Incomplete synthetic export set')
        files[name] = source.read_bytes()
    files['README.md'] = (HERE.parents[1] / 'docs/development/REMARKABLE-DEVICE.md').read_bytes()
    files['SERVER.sha256'] = f'{digest}  timekeeper-server.zip\n'.encode()
    destination.mkdir(mode=0o700)
    (destination / 'mixed').mkdir(mode=0o700)
    checksums = []
    for name, data in sorted(files.items()):
        with (destination / name).open('xb') as out:
            out.write(data)
        checksums.append(f'{sha256(data).hexdigest()}  {name}\n')
    with (destination / 'SHA256SUMS').open('x', encoding='ascii') as out:
        out.writelines(checksums)
    print('PASS retained six synthetic notebooks, checked edits and expected Markdown')


def probe(command, failure, expected=None):
    # Avoid printing host environment, private paths or browser startup diagnostics.
    try:
        result = subprocess.run(command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, timeout=60, check=True)
    except (OSError, subprocess.SubprocessError):
        raise SystemExit(failure) from None
    if expected and not re.search(expected, result.stdout, re.MULTILINE):
        raise SystemExit(failure)


def prerequisites(args):
    isolated = namespace()
    if args.install:
        check_user_manager()
    # Finding bwrap on PATH does not imply that unprivileged namespaces work.
    probe([*isolated, '--ro-bind', sys.base_prefix, '/python', PYTHON, '-I', '-B', '-c',
           'import os, socket, sys; sys.exit({name for _, name in socket.if_nameindex()} != {"lo"} '
           f'or (os.getuid(), os.getgid()) != {(os.getuid(), os.getgid())})'],
          'Cannot run isolated Python 3.13 as the caller. Check bubblewrap and network namespace support. '
          'See the RootlessKit option in docs/development/REMARKABLE-RIG.md.')
    probe(['javac', '--version'], 'Use the JDK 21 compiler on PATH.', rb'^javac 21[.\s]')
    java = shutil.which('java')
    if not java:
        raise SystemExit('Use JDK 21 on PATH.')
    jdk = Path(java).resolve().parents[1]
    probe([*isolated, '--ro-bind', jdk, '/jdk', '/jdk/bin/java', '--version'],
          'Cannot run JDK 21 in the test namespace.', rb'^(openjdk|java) 21[.\s]')
    if args.postgres:
        with tempfile.TemporaryDirectory() as work:
            probe([*isolated, *launcher(args.postgres, Path(work))],
                  'Cannot start an isolated PostgreSQL cluster. Check the package and its runtime libraries.')
    if args.application or args.evidence:
        if not os.access(jdk / 'bin/keytool', os.X_OK):
            raise SystemExit('Install the complete JDK 21 including keytool.')
        probe([*isolated, 'openssl', 'version'], 'The application test needs OpenSSL 3 under /usr.', rb'^OpenSSL 3\.')
    if args.evidence:
        from check_application import PANEL, browser_mounts
        browser = args.browser or 'chromium'
        probe([*isolated, *browser_mounts(browser), '/node', PANEL, '--check'],
              f'Desktop cannot launch {browser}. Check Node 24, the locked web dependencies and Linux browser libraries.')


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


def environment(work):
    try:
        venv.EnvBuilder(with_pip=True).create(work / 'env')
    except (OSError, subprocess.SubprocessError):
        raise SystemExit('Cannot create a temporary environment. Check Python 3.13 venv, pip and temporary storage.') from None
    return work / 'env/bin/python'


def wheels(python, directory, offline, check=False):
    pip = [python, '-I', '-m', 'pip', '--isolated', '--disable-pip-version-check', '--no-input', '--no-cache-dir']
    pinned = ['--no-deps', '--require-hashes', '--only-binary=:all:', '-r', HERE / 'requirements.txt']
    if check:
        probe([*pip, 'install', '--dry-run', '--no-index', '--find-links', directory, *pinned],
              'Cannot verify the pinned wheels. Check the offline directory and regenerate it with --save-downloads.')
        return
    if not offline:
        subprocess.run([*pip, 'download', '--dest', directory, *pinned], check=True)
    subprocess.run([*pip, 'install', '--no-index', '--find-links', directory, *pinned], check=True)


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
    parser.add_argument('--check', action='store_true', help='Check local prerequisites without downloading or installing')
    parser.add_argument('--distribution', type=Path, help='Trusted server ZIP with adjacent .sha256, optional for --check')
    sources = parser.add_mutually_exclusive_group()
    sources.add_argument('--save-downloads', type=Path, help='New directory for the pinned wheels, image reader and server')
    sources.add_argument('--offline', type=Path, help='Use a previously saved set of downloads without network access')
    parser.add_argument('--application', action='store_true', help='Also run the packaged application with synthetic owners')
    parser.add_argument('--postgres', type=Path, help='Repeat worker checks using e.g. /usr/lib/postgresql/18')
    parser.add_argument('--postgres-desktop', action='store_true', help='Use a PostgreSQL-profile ZIP for Desktop')
    parser.add_argument('--instance-restore', action='store_true', help='Restore an encrypted backup in the disposable Desktop test')
    parser.add_argument('--upgrade-from', type=Path, help='Also upgrade a manual selection from a previous trusted server ZIP')
    parser.add_argument('--evidence', type=Path, help='Include the Desktop test in a new screenshot directory')
    parser.add_argument('--browser', choices=('chromium', 'webkit'), help='Browser for --evidence (default chromium)')
    parser.add_argument('--exports', type=Path, help='Keep verified synthetic device samples in a new directory')
    parser.add_argument('--install', action='store_true', help='After rehearsal, install or restart the systemd user service')
    args = parser.parse_args()
    check_desktop(parser, args)
    os.umask(0o077)
    if not args.check and not args.distribution:
        parser.error('A rehearsal requires --distribution')
    if args.distribution:
        distribution = args.distribution.resolve()
        digest = distribution_digest(distribution)
        if args.upgrade_from:
            verify_upgrade(args.upgrade_from.resolve(), digest)
    if args.evidence and args.evidence.exists():
        parser.error('--evidence needs a new directory')
    if args.save_downloads and args.save_downloads.exists():
        parser.error('--save-downloads needs a new directory')
    if args.exports:
        if args.exports.exists() or args.exports.is_symlink() or not args.exports.parent.is_dir():
            parser.error('--exports needs a new directory under an existing parent')
        for other in (args.evidence, args.save_downloads, args.offline):
            if other and (args.exports.resolve().is_relative_to(other.resolve())
                          or other.resolve().is_relative_to(args.exports.resolve())):
                parser.error('Keep --exports separate from downloads and screenshots')
    prerequisites(args)
    with tempfile.TemporaryDirectory(prefix='dv-setup-') as tmp:
        work = Path(tmp)
        python = environment(work)
        downloads = (args.offline or args.save_downloads or work / 'downloads').resolve()
        if args.check:
            if args.offline:
                obtain(downloads, True)
                wheels(python, downloads, True, check=True)
            print('PASS local prerequisites. No rehearsal or installation was run.')
            return
        if not args.offline:
            downloads.mkdir(mode=0o700)
        server, images = obtain(downloads, bool(args.offline))
        wheels(python, downloads, bool(args.offline))
        inputs = ['--distribution', distribution, '--images', images]
        figures = [python, '-B', HERE / 'check_figures.py', *inputs, '--output', work / 'figures']
        if args.exports:
            figures.append('--mixed')
        subprocess.run(figures, check=True)
        extra = ['--application'] if args.application else []
        if args.postgres:
            extra.extend(['--postgres', args.postgres.resolve()])
        if args.postgres_desktop:
            extra.append('--postgres-desktop')
        if args.instance_restore:
            extra.append('--instance-restore')
        if args.upgrade_from:
            extra.extend(['--upgrade-from', args.upgrade_from.resolve()])
        if args.evidence:
            extra.extend(['--evidence', args.evidence.resolve(), '--browser', args.browser or 'chromium'])
            if args.exports:
                extra.extend(['--inline-fixture', work / 'figures' / 'inline.rmdoc',
                              '--inline-edit', work / 'figures' / 'inline-detached.rmdoc'])
        subprocess.run([python, '-B', HERE / 'check_rig.py', *inputs, '--rmfakecloud', server, *extra], check=True)
        if args.exports:
            save_exports(work / 'figures', args.exports, digest)
        if args.install:
            install(python, distribution, server, images)
        print('PASS clean installation and readback' if args.install else 'PASS clean rehearsal without installation')


if __name__ == '__main__':
    main()
