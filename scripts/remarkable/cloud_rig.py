"""Provision a private Linux rmfakecloud fixture or run its isolated HTTP bridge."""

import argparse
import asyncio
import fcntl
import hashlib
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import platform
import pwd
import secrets
import shutil
import socket
import stat
import subprocess
import sys
import tempfile
import time
from urllib.request import urlopen


NAME = 'dagsverk-rmfakecloud'
UNIT = f'{NAME}.service'
ROOT = Path.home() / '.local/share' / NAME
SOCKET = ROOT / 'run/cloud.sock'
SERVER = ROOT / 'rmfakecloud-x64'
RELEASE = 'https://github.com/ddvk/rmfakecloud/releases/download/v0.0.34/rmfakecloud-x64'
SERVER_SHA256 = 'e32879291d9e50bd9017a8396c617c02dadf5c9fc9fea4b3c9a5a76ba3f5a865'
LOCAL = ('127.0.0.1', 3000)
PYTHON = '/python/bin/python3.13'
SCRIPT = Path(__file__).resolve()
ROOTLESSKIT = 'DAGSVERK_RIG_ROOTLESSKIT'


def verify(path, expected):
    with path.open('rb') as stream:
        actual = hashlib.file_digest(stream, 'sha256').hexdigest()
    if actual != expected:
        raise SystemExit(f'Digest mismatch for {path.name}')
    return actual


def distribution_digest(path):
    checksum = path.with_suffix(path.suffix + '.sha256')
    if not path.is_file() or not checksum.is_file():
        raise SystemExit('Provide a trusted server ZIP and its adjacent .sha256 checksum')
    fields = checksum.read_text().split()
    if not fields:
        raise SystemExit('Empty distribution checksum')
    return verify(path, fields[0])


def verify_upgrade(previous, current_digest):
    digest = distribution_digest(previous)
    if digest == current_digest:
        raise SystemExit('The upgrade requires two different server packages')
    return digest


def private(directory):
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    info = directory.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
        raise SystemExit(f'Expected an owner-only directory at {directory}')


def check_secrets():
    for name in ('login.json', 'jwt.key'):
        info = (ROOT / name).lstat()
        if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
            raise SystemExit(f'Expected a private regular file for {name}')


def use_rootlesskit():
    setting = os.environ.get(ROOTLESSKIT, '0')
    if setting not in ('0', '1'):
        raise SystemExit(f'Set {ROOTLESSKIT} to 0 or 1')
    return setting == '1'


def namespace():
    if (sys.platform != 'linux' or platform.machine() != 'x86_64' or not shutil.which('bwrap')
            or sys.version_info[:2] != (3, 13)):
        raise SystemExit('Requires Linux x86-64, Python 3.13 and bubblewrap with network namespaces')
    # The upstream HTTP and MQTT listeners use wildcard addresses. Always isolate the network
    # with bubblewrap, even when RootlessKit provides the outer user namespace.
    command = ['bwrap', '--unshare-all']
    if use_rootlesskit():
        if not os.getuid() or not os.getgid():
            raise SystemExit('Run the rootless rig from a normal user account')
        if not all(shutil.which(tool) for tool in ('rootlesskit', 'newuidmap', 'newgidmap')):
            raise SystemExit('The rootless rig needs RootlessKit and uidmap on PATH')
        # Inside RootlessKit the caller is UID 0. Map it back to the caller's numeric
        # identity for private files and programs such as initdb that refuse root.
        command = ['rootlesskit', '--pidns', *command, '--unshare-user',
                   '--uid', str(os.getuid()), '--gid', str(os.getgid()), '--cap-drop', 'ALL']
    return command + [
        '--die-with-parent', '--new-session', '--clearenv',
        '--ro-bind', '/usr', '/usr', '--symlink', 'usr/bin', '/bin', '--symlink', 'usr/lib', '/lib',
        '--symlink', 'usr/lib64', '/lib64', '--proc', '/proc', '--dev', '/dev', '--tmpfs', '/tmp',
        '--setenv', 'HOME', '/tmp', '--setenv', 'LANG', 'C.UTF-8', '--setenv', 'PATH', '/jdk/bin:/usr/bin',
        '--chdir', '/tmp',
    ]


def bridge(mode):
    return ['--ro-bind', sys.base_prefix, '/python', '--ro-bind', SCRIPT, '/rig.py',
            PYTHON, '-I', '-B', '/rig.py', mode]


def check_socket_path():
    if len(os.fsencode(SOCKET)) >= 108:
        raise SystemExit('Home path too long for a private Linux socket')


def prepare(source):
    namespace()
    check_socket_path()
    private(ROOT)
    if any(ROOT.iterdir()) and not (ROOT / '.fixture-v1').is_file():
        raise SystemExit('Refusing to replace an unrelated directory')
    (ROOT / '.fixture-v1').touch(exist_ok=True)
    for name in ('data', 'run', 'client'):
        private(ROOT / name)
    with tempfile.TemporaryDirectory(dir=ROOT) as work:
        candidate = Path(work) / SERVER.name
        if source:
            shutil.copyfile(source, candidate)
        elif not SERVER.exists():
            with urlopen(RELEASE, timeout=60) as response, candidate.open('xb') as out:
                if not response.url.startswith('https://'):
                    raise SystemExit('Expected an HTTPS release download')
                shutil.copyfileobj(response, out)
        if candidate.exists():
            verify(candidate, SERVER_SHA256)
            candidate.chmod(0o500)
            candidate.replace(SERVER)
        verify(SERVER, SERVER_SHA256)
        for name, value in (
                ('login.json', json.dumps(dict(email='compatibility@example.invalid', password=secrets.token_urlsafe(32)))),
                ('jwt.key', secrets.token_urlsafe(48))):
            destination = ROOT / name
            if not destination.exists():
                if any((ROOT / 'data').iterdir()):
                    raise SystemExit('Existing data has missing secrets. Restore the original private directory.')
                with destination.open('x') as out:
                    out.write(value + '\n')
        check_secrets()
        launcher = Path(work) / SCRIPT.name
        shutil.copyfile(SCRIPT, launcher)
        launcher.replace(ROOT / SCRIPT.name)
        interpreter = Path(work) / 'python3.13'
        interpreter.symlink_to(Path(sys.executable).resolve())
        interpreter.replace(ROOT / interpreter.name)
    print(f'Prepared {ROOT}. Only use synthetic data.', flush=True)


def serve():
    private(ROOT)
    private(ROOT / 'run')
    private(ROOT / 'data')
    check_secrets()
    verify(SERVER, SERVER_SHA256)
    command = namespace() + [
        '--ro-bind', SERVER, '/rmfakecloud', '--ro-bind', ROOT / 'login.json', '/login.json',
        '--ro-bind', ROOT / 'jwt.key', '/jwt.key', '--bind', ROOT / 'data', '/data',
        '--bind', ROOT / 'run', '/run',
    ] + bridge('server')
    os.execvp(command[0], command)


def bootstrap(process):
    for _ in range(150):
        if process.returncode is not None:
            raise SystemExit('rmfakecloud stopped during startup')
        http = HTTPConnection(*LOCAL, timeout=5)
        try:
            http.request('GET', '/health')
            if http.getresponse().status == 200:
                break
        except OSError:
            pass
        finally:
            http.close()
        time.sleep(0.1)
    else:
        raise SystemExit('rmfakecloud did not become ready')
    # First login creates the administrator. Do this before exposing the private socket.
    http = HTTPConnection(*LOCAL, timeout=10)
    try:
        http.request('POST', '/ui/api/login', Path('/login.json').read_bytes(), {'Content-Type': 'application/json'})
        if http.getresponse().status != 200:
            raise SystemExit('Synthetic account login failed')
    finally:
        http.close()


async def relay(reader, writer):
    try:
        while data := await reader.read(65536):
            writer.write(data)
            await writer.drain()
    finally:
        writer.close()


async def forward(reader, writer, connect):
    try:
        upstream, peer = await connect()
        await asyncio.gather(relay(reader, peer), relay(upstream, writer))
    except OSError:
        pass
    finally:
        writer.close()


async def isolated(mode, arguments):
    if {name for _, name in socket.if_nameindex()} != {'lo'}:
        raise SystemExit('Expected isolated loopback')
    if mode == 'server':
        lock = Path('/run/lock').open('w')
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise SystemExit('The private service is already running')
        process = await asyncio.create_subprocess_exec(
            '/rmfakecloud', stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            env=dict(DATADIR='/data', PORT='3000', STORAGE_URL='http://127.0.0.1:3000',
                     JWT_SECRET_KEY=Path('/jwt.key').read_text().strip(), LOGLEVEL='error',
                     GOMAXPROCS='2', HASH_SCHEMA_VERSION='3', OPEN_REGISTRATION='false'))
        await asyncio.to_thread(bootstrap, process)
        endpoint = Path('/run/cloud.sock')
        endpoint.unlink(missing_ok=True)
        listener = await asyncio.start_unix_server(
            lambda r, w: forward(r, w, lambda: asyncio.open_connection(*LOCAL)), endpoint)
    else:
        listener = await asyncio.start_server(
            lambda r, w: forward(r, w, lambda: asyncio.open_unix_connection('/cloud.sock')), *LOCAL)
        process = await asyncio.create_subprocess_exec(*arguments)
    async with listener:
        return await process.wait()


def status():
    with socket.socket(socket.AF_UNIX) as client:
        client.settimeout(3)
        client.connect(os.fspath(SOCKET))
        http = HTTPConnection(*LOCAL)
        http.sock = client
        try:
            http.request('GET', '/health')
            if http.getresponse().status != 200:
                raise SystemExit('rmfakecloud health check failed')
        finally:
            http.close()
    print(f'Healthy on private socket {SOCKET}')


def check_user_manager():
    check_socket_path()
    if Path.home() != Path(pwd.getpwuid(os.getuid()).pw_dir):
        raise SystemExit('Install the user unit from your normal home. Use prepare and serve with a temporary home.')
    try:
        subprocess.run(['systemctl', '--user', 'show', '--property=Version'], check=True,
                       timeout=15, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    except (OSError, subprocess.SubprocessError):
        raise SystemExit('The systemd user manager is unavailable. Omit --install for a disposable rig.') from None


def install(source):
    check_user_manager()
    unit = Path.home() / '.config/systemd/user' / UNIT
    launcher = f'%h/.local/share/{NAME}'
    environment = f'Environment={ROOTLESSKIT}=1\n' if use_rootlesskit() else ''
    content = f"""[Unit]
Description=Dagsverk isolated rmfakecloud test fixture

[Service]
{environment}ExecStart={launcher}/python3.13 -I -B {launcher}/cloud_rig.py serve
UMask=0077
Restart=on-failure
RestartSec=5s
LimitCORE=0

[Install]
WantedBy=default.target
"""
    if unit.is_symlink() or (unit.exists() and unit.read_text() != content):
        raise SystemExit(f'Existing user unit differs at {unit}')
    prepare(source)
    unit.parent.mkdir(parents=True, exist_ok=True)
    if not unit.exists():
        with unit.open('x') as out:
            out.write(content)
    for action in (['daemon-reload'], ['enable', UNIT], ['restart', UNIT]):
        subprocess.run(['systemctl', '--user', *action], check=True)
    for _ in range(150):
        try:
            return status()
        except OSError:
            time.sleep(0.2)
    raise SystemExit(f'Check systemctl --user status {UNIT}')


def main():
    os.umask(0o077)
    if SCRIPT == Path('/rig.py') and sys.argv[1:2] in (['client'], ['server']):
        raise SystemExit(asyncio.run(isolated(sys.argv[1], sys.argv[2:])))
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(required=True, dest='action')
    for action in ('prepare', 'install'):
        commands.add_parser(action).add_argument('--rmfakecloud', type=Path, help='Local v0.0.34 x64 release instead of download')
    commands.add_parser('serve')
    commands.add_parser('status')
    args = parser.parse_args()
    if args.action == 'prepare':
        prepare(args.rmfakecloud)
    elif args.action == 'install':
        install(args.rmfakecloud)
    elif args.action == 'serve':
        serve()
    else:
        try:
            status()
        except OSError:
            raise SystemExit('The private service is unavailable')


if __name__ == '__main__':
    main()
