"""Test setup, restart and repeated installation without touching a permanent rmfakecloud rig."""

import argparse
from contextlib import ExitStack, contextmanager
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import time

from postgres_rig import check_desktop


HERE = Path(__file__).resolve().parent
LAUNCHER = [sys.executable, '-B', HERE / 'cloud_rig.py']


@contextmanager
def service(env):
    with subprocess.Popen([*LAUNCHER, 'serve'], env=env) as process:
        try:
            for _ in range(60):
                if process.poll() is not None:
                    raise SystemExit('Temporary rig stopped')
                status = subprocess.run([*LAUNCHER, 'status'], env=env, stderr=subprocess.DEVNULL)
                if status.returncode == 0:
                    break
                time.sleep(0.25)
            else:
                raise SystemExit('Temporary rig failed to start')
            yield
        finally:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()


def application(command, env, running, home):
    """Rotate only this temporary provider's key, once, while Dagsverk is running."""
    with socket.socket(socket.AF_UNIX) as control:
        control.bind(str(home / 'restart.sock'))
        control.listen(1)
        control.settimeout(0.5)
        with subprocess.Popen([*command, '--test-reconnect'], env=env) as check:
            while check.poll() is None:
                try:
                    request, _ = control.accept()
                except TimeoutError:
                    continue
                with request:
                    running.close()
                    key = home / '.local/share/dagsverk-rmfakecloud/jwt.key'
                    key.write_text(secrets.token_urlsafe(48))
                    running.enter_context(service(env))
                    request.sendall(b'1')
                break
            else:
                raise SystemExit('Application stopped before the disposable provider restart')
            if check.wait() != 0:
                raise SystemExit('Application check failed after the disposable provider restart')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--distribution', type=Path, required=True)
    parser.add_argument('--images', type=Path)
    parser.add_argument('--rmfakecloud', type=Path, help='Optional offline copy of the pinned release')
    parser.add_argument('--application', action='store_true', help='Also exercise the packaged server and encrypted storage')
    parser.add_argument('--postgres', type=Path, help='Repeat the disposable worker scenario on PostgreSQL')
    parser.add_argument('--postgres-desktop', action='store_true', help='Use a PostgreSQL-profile ZIP for Desktop')
    parser.add_argument('--instance-restore', action='store_true', help='Recover a fresh synthetic Desktop instance')
    parser.add_argument('--upgrade-from', type=Path, help='Also upgrade a manual selection from a previous trusted server ZIP')
    parser.add_argument('--evidence', type=Path, help='Include the application and its Desktop UI with synthetic evidence')
    parser.add_argument('--inline-fixture', type=Path, help='Include the disposable one-page sample from check_figures')
    parser.add_argument('--inline-edit', type=Path, help='Test a lost picture attachment on the disposable sample')
    parser.add_argument('--browser', choices=('chromium', 'webkit'), help='Browser for --evidence (default chromium)')
    args = parser.parse_args()
    check_desktop(parser, args)
    if args.inline_fixture:
        sample = args.inline_fixture
        if (not args.evidence or sample.name != 'inline.rmdoc' or not sample.is_file()
                or sample.is_symlink() or sample.stat().st_size > 5_000_000):
            parser.error('--inline-fixture needs the generated inline.rmdoc and --evidence')
    if args.inline_edit:
        sample = args.inline_edit
        if (not args.inline_fixture or sample != args.inline_fixture.with_name('inline-detached.rmdoc')
                or not sample.is_file() or sample.is_symlink() or sample.stat().st_size > 5_000_000):
            parser.error('--inline-edit needs the matching synthetic edit from check_figures')
    if args.upgrade_from:
        from cloud_rig import distribution_digest, verify_upgrade
        verify_upgrade(args.upgrade_from.resolve(), distribution_digest(args.distribution.resolve()))
    # Keep the socket path below the Linux sockaddr_un limit even on long CI workspace paths.
    with tempfile.TemporaryDirectory(prefix='dv-rig-', dir='/tmp') as home:
        env = dict(os.environ, HOME=home)
        if args.evidence:
            env.setdefault('PLAYWRIGHT_BROWSERS_PATH', str(Path.home() / '.cache/ms-playwright'))
        prepare = [*LAUNCHER, 'prepare']
        if args.rmfakecloud:
            prepare.extend(['--rmfakecloud', args.rmfakecloud])
        probe = [sys.executable, '-B', HERE / 'check_cloud.py', '--distribution', args.distribution]
        images = ['--images', args.images] if args.images else []
        root = Path(home) / '.local/share/dagsverk-rmfakecloud'
        subprocess.run(prepare, env=env, check=True)
        with service(env):
            subprocess.run([*probe, '--seed', *images], env=env, check=True)
        saved = root / 'client/fixture.json'
        original = saved.read_bytes()
        subprocess.run(prepare, env=env, check=True)
        with ExitStack() as running:
            running.enter_context(service(env))
            subprocess.run([*probe, '--persistent'], env=env, check=True)
            if saved.read_bytes() != original:
                raise SystemExit('Did not reuse the original device')
            retry = subprocess.run([*probe, '--seed', *images], env=env, capture_output=True)
            if retry.returncode == 0 or b'Refusing to seed an existing root' not in retry.stderr:
                raise SystemExit('Unexpected result from repeated initialization')
            subprocess.run([*probe, '--persistent'], env=env, check=True)
            print('PASS repeat setup, restart, device reuse and refusal to reseed', flush=True)
            sample = ['--desktop-fixture', Path(home) / 'desktop'] if args.evidence else []
            subprocess.run([*probe, '--rmfakecloud', root / 'rmfakecloud-x64', *images, *sample], env=env, check=True)
            if args.inline_fixture:
                shutil.copyfile(args.inline_fixture, Path(home) / 'desktop' / 'inline.rmdoc')
                if args.inline_edit:
                    shutil.copyfile(args.inline_edit, Path(home) / 'desktop' / 'inline-detached.rmdoc')
            if args.postgres:
                subprocess.run([*probe, '--rmfakecloud', root / 'rmfakecloud-x64', *images,
                                '--postgres', args.postgres], env=env, check=True)
            if args.application or args.evidence:
                app = [sys.executable, '-B', HERE / 'check_application.py', '--distribution', args.distribution]
                if args.evidence:
                    app.extend(['--browser', args.browser or 'chromium', *sample])
                if args.postgres_desktop:
                    app.extend(['--postgres', args.postgres])
                evidence = ['--evidence', args.evidence] if args.evidence else []
                restore = ['--instance-restore'] if args.instance_restore else []
                application([*app, *evidence, *restore], env, running, Path(home))
                if args.upgrade_from:
                    # A new namespace gives the previous version an empty database and its own keys.
                    subprocess.run([*app, '--upgrade-from', args.upgrade_from, '--evidence', args.evidence / 'upgrade'],
                                   env=env, check=True)


if __name__ == '__main__':
    main()
