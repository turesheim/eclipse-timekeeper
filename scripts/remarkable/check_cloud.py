"""Exercise packaged readers against a disposable or persistent isolated rmfakecloud."""

import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from zipfile import ZipFile

from cloud_rig import ROOT, SERVER_SHA256, SOCKET, bridge, check_secrets, namespace, private, verify
from postgres_rig import launcher

HERE = Path(__file__).resolve().parent
IMAGE_REVISION = '814a313c92d65eb8c9e13f2557a168003aa60718'
IMAGE_SHA256 = '8ef8e9bdeb0395c5256ee781a0bb752bb78d5d211340297775bf760ffe7d4e80'


def fixture(work, images, *, fresh=False):
    directory = work / 'notebook'
    env = os.environ.copy()
    arguments = [sys.executable, '-B', HERE / 'probe.py', directory]
    if images:
        verify(images, IMAGE_SHA256)
        env['PYTHONPATH'] = str(images / f'rmscene-{IMAGE_REVISION}' / 'src')
        arguments.append('--images')
    subprocess.run(arguments, cwd=HERE, check=True, env=env)
    if images:
        shutil.copyfile(HERE.parents[1] / 'server/web/tests/fixtures/banner.png', directory / 'foto.png')
    sources = ['PlainText.java', 'TextReader.java', 'NotebookFixture.java', 'SceneProbe.java']
    subprocess.run(['javac', '--release', '21', '-proc:none', '-d', work, *sources], cwd=HERE, check=True)
    command = ['java', '-Djava.awt.headless=true', '-cp', work, 'SceneProbe', directory]
    if fresh:
        command.append('--fresh')
    subprocess.run(command, check=True)
    return directory


def client(work, distribution, sources=('CloudProbe.java', 'WorkerProbe.java')):
    checksum = distribution.with_suffix(distribution.suffix + '.sha256')
    digest = verify(distribution, checksum.read_text().split()[0])
    print('Dagsverk distribution SHA-256', digest, flush=True)
    classes = work / 'client'
    classes.mkdir()
    with ZipFile(distribution) as archive:
        for info in archive.infolist():
            if not info.filename.startswith(('timekeeper-server/app/', 'timekeeper-server/lib/')):
                continue
            name = Path(info.filename).name
            if name.endswith('.jar'):
                with archive.open(info) as source, (classes / name).open('xb') as target:
                    shutil.copyfileobj(source, target)
    subprocess.run(['javac', '--release', '21', '-proc:none', '-cp', str(classes / '*'),
                    '-d', classes, *(HERE / name for name in sources)], check=True)
    return classes


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument('--rmfakecloud', type=Path, help='rmfakecloud-x64 v0.0.34 for the disposable test')
    mode.add_argument('--persistent', action='store_true', help='Pair once and check the private service')
    mode.add_argument('--seed', action='store_true', help='Initialize only an empty private rig with a synthetic notebook')
    parser.add_argument('--distribution', required=True, type=Path, help='Packaged server ZIP with adjacent .sha256')
    parser.add_argument('--images', type=Path, help='Optional pinned experimental rmscene source ZIP')
    parser.add_argument('--desktop-fixture', type=Path, help='New directory for the disposable worker’s synthetic note and PNG')
    parser.add_argument('--postgres', type=Path, help='PostgreSQL package directory for the disposable worker')
    args = parser.parse_args()
    if args.postgres and (not args.rmfakecloud or args.desktop_fixture):
        parser.error('PostgreSQL requires a separate disposable worker run with --rmfakecloud')
    if args.desktop_fixture and not args.rmfakecloud:
        parser.error('Only the disposable worker can supply a Desktop fixture')
    if args.persistent and args.images:
        parser.error('--images is only used to generate fixtures with --seed or --rmfakecloud')
    command = namespace()
    os.umask(0o077)
    if not shutil.which('java') or not shutil.which('javac'):
        raise SystemExit('Requires JDK 21 on PATH')
    java = Path(shutil.which('java')).resolve().parents[1]
    with tempfile.TemporaryDirectory(prefix='dagsverk-rmfakecloud-') as tmp:
        work = Path(tmp)
        if args.rmfakecloud:
            server = work / 'rmfakecloud'
            shutil.copyfile(args.rmfakecloud, server)
            verify(server, SERVER_SHA256)
            server.chmod(0o500)
            command.extend(['--ro-bind', server, '/rmfakecloud', '--ro-bind-try', '/etc/fonts', '/etc/fonts',
                            '--ro-bind-try', '/var/cache/fontconfig', '/var/cache/fontconfig'])
            if args.desktop_fixture:
                args.desktop_fixture.mkdir(mode=0o700)
                command.extend(['--bind', args.desktop_fixture.resolve(), '/desktop-fixture'])
        else:
            private(ROOT)
            private(ROOT / 'client')
            private(ROOT / 'run')
            check_secrets()
            if not SOCKET.is_socket():
                raise SystemExit('Start the private rmfakecloud rig first')
            command.extend(['--ro-bind', SOCKET, '/cloud.sock', '--ro-bind', ROOT / 'login.json', '/login.json',
                            '--bind', ROOT / 'client', '/device'])
        classes = client(work, args.distribution)
        command.extend(['--ro-bind', java, '/jdk', '--ro-bind', classes, '/client'])
        if not args.persistent:
            notebook = fixture(work, args.images.resolve() if args.images else None)
            command.extend(['--ro-bind', notebook, '/notebook'])
        if not args.rmfakecloud:
            command.extend(bridge('client'))
        if args.postgres:
            command.extend(launcher(args.postgres, work))
        command.append('/jdk/bin/java')
        if args.postgres:
            command.extend(['-Duser.home=/tmp', '-Ddagsverk.rig.postgres=true'])
        command.extend(['-XX:ActiveProcessorCount=2', '-Xmx512m', '-Djava.awt.headless=true',
                        '-cp', '/client:/client/*', 'net.resheim.timekeeper.server.CloudProbe'])
        if not args.rmfakecloud:
            command.append('seed' if args.seed else 'check')
        result = subprocess.run(command, timeout=240 if args.postgres else 150)
        if result.returncode:
            raise SystemExit('Isolated cloud probe failed')


if __name__ == '__main__':
    main()
