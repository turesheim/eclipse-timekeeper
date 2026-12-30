"""Add a disposable PostgreSQL cluster to the isolated rmfakecloud worker test."""

from contextlib import ExitStack, contextmanager
import os
from pathlib import Path
import re
import secrets
import socket
import subprocess
import sys


def check_desktop(parser, args):
    if args.upgrade_from and not (args.distribution and args.evidence):
        parser.error('--upgrade-from requires --distribution and --evidence in a fresh directory')
    if args.browser and not args.evidence:
        parser.error('--browser requires --evidence in a fresh directory')
    if args.instance_restore and not args.evidence:
        parser.error('--instance-restore requires --evidence in a fresh directory')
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
    desktop = Path('/probes/check_application.py').is_file()
    restore = desktop and Path('/web/instance_panel.mjs').is_file()

    @contextmanager
    def cluster(port, secret):
        name = f'cluster-{port}'
        password = secrets.token_urlsafe(32)
        with Path(secret).open('x') as file:
            file.write(password + '\n')
        run('initdb', '-D', name, '-U', 'fixture', f'--pwfile={secret}', '--no-locale', '--encoding=UTF8',
            '--auth-host=scram-sha-256', '--auth-local=scram-sha-256')
        if not desktop:
            Path(secret).unlink()
        # JDBC reads this private file. The password never becomes part of a command line or a JDBC URL.
        with Path('.pgpass').open('x' if port == 5432 else 'a') as file:
            file.write(f'127.0.0.1:{port}:postgres:fixture:{password}\n')
        run('pg_ctl', '-D', name, '-l', f'/tmp/{name}.log', '-w', 'start',
            '-o', f'-h 127.0.0.1 -p {port} -k /tmp -c shared_buffers=24MB -c max_connections=32')
        try:
            print(f'PASS isolated cluster started with {summary}', flush=True)
            yield
        finally:
            run('pg_ctl', '-D', name, '-m', 'fast', '-w', 'stop')
            if desktop:
                Path(secret).unlink()

    with ExitStack() as clusters:
        clusters.enter_context(cluster(5432, 'secret'))
        if restore:
            clusters.enter_context(cluster(5433, 'destination-secret'))
        if command:
            subprocess.run(command, check=True, timeout=900 if restore else 600 if desktop else 150)


if __name__ == '__main__':
    isolated(sys.argv[1], sys.argv[2:])
