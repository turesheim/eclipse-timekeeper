"""Add a disposable PostgreSQL cluster to the isolated rmfakecloud worker test."""

import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import sys


def check_desktop(parser, args):
    if args.postgres_desktop and not (args.postgres and args.evidence):
        parser.error('--postgres-desktop requires --postgres and --evidence with a PostgreSQL-profile distribution')


def launcher(package, work):
    """Mount only a trusted Debian-style server installation, never a data directory."""
    package = package.resolve()
    version = package.name
    if version not in ('17', '18') or package.parent.parts[-2:] != ('lib', 'postgresql'):
        raise SystemExit('Use a PostgreSQL 17 or 18 package directory such as /usr/lib/postgresql/18.')
    prefix = package.parents[2]
    share = prefix / 'share/postgresql' / version
    library = prefix / 'lib/x86_64-linux-gnu/libpq.so.5'
    if (not all(os.access(package / 'bin' / exe, os.X_OK) for exe in ('postgres', 'pg_ctl', 'initdb'))
            or not (share / 'postgres.bki').is_file() or not library.is_file()):
        raise SystemExit('Missing PostgreSQL server, shared files or libpq5.')
    # initdb needs a name for the effective user. Keep the host account list out of the namespace.
    passwd = work / 'passwd'
    passwd.write_text(f'fixture:x:{os.getuid()}:{os.getgid()}::/tmp:/bin/false\n')
    return [
        '--ro-bind', package, f'/pg/lib/postgresql/{version}',
        '--ro-bind', share, f'/pg/share/postgresql/{version}',
        '--ro-bind', library.resolve(), '/pg/libpq.so.5',
        '--ro-bind', passwd, '/etc/passwd',
        '--ro-bind', sys.base_prefix, '/python',
        '--ro-bind', Path(__file__).resolve(), '/postgres_rig.py',
        '/python/bin/python3.13', '-I', '-B', '/postgres_rig.py', version,
    ]


def isolated(version, command):
    if (Path(__file__) != Path('/postgres_rig.py') or Path.cwd() != Path('/tmp') or os.geteuid() == 0
            or {name for _, name in socket.if_nameindex()} != {'lo'} or version not in ('17', '18')):
        raise SystemExit('PostgreSQL requires the disposable loopback-only namespace.')
    os.umask(0o077)
    binary = Path('/pg/lib/postgresql') / version / 'bin'

    def run(exe, *args):
        return subprocess.run([binary / exe, *args], env=dict(os.environ, LD_LIBRARY_PATH='/pg'),
                              stdin=subprocess.DEVNULL, capture_output=True, check=True, timeout=40).stdout

    summary = run('postgres', '--version').decode().strip()
    if not re.match(rf'^postgres \(PostgreSQL\) {version}\.', summary):
        raise SystemExit('PostgreSQL binary version does not match its package directory.')
    password = secrets.token_urlsafe(32)
    with Path('secret').open('x') as file:
        file.write(password + '\n')
    run('initdb', '-D', 'cluster', '-U', 'fixture', '--pwfile=secret', '--no-locale', '--encoding=UTF8',
        '--auth-host=scram-sha-256', '--auth-local=scram-sha-256')
    desktop = Path('/probes/check_application.py').is_file()
    if not desktop:
        Path('secret').unlink()
    # JDBC reads this private file. The password never becomes part of a command line or a JDBC URL.
    with Path('.pgpass').open('x') as file:
        file.write(f'127.0.0.1:5432:postgres:fixture:{password}\n')
    run('pg_ctl', '-D', 'cluster', '-l', '/tmp/server.log', '-w', 'start',
        '-o', '-h 127.0.0.1 -p 5432 -k /tmp -c shared_buffers=24MB -c max_connections=32')
    try:
        print(f'PASS isolated cluster started with {summary}', flush=True)
        if command:
            timeout = 600 if desktop else 150
            subprocess.run(command, check=True, timeout=timeout)
    finally:
        if desktop:
            Path('secret').unlink()
        run('pg_ctl', '-D', 'cluster', '-m', 'fast', '-w', 'stop')


if __name__ == '__main__':
    isolated(sys.argv[1], sys.argv[2:])
