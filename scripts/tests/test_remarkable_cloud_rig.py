"""Exercise provisioning failure modes offline, without installing a unit or starting the server."""

import asyncio
import hashlib
import importlib.util
from io import StringIO
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import AsyncMock, MagicMock, patch
from zipfile import ZipFile


@unittest.skipUnless(sys.platform == 'linux', 'The rmfakecloud rig uses Linux namespaces')
class CloudRigTest(unittest.TestCase):
    def setUp(self):
        path = Path(__file__).resolve().parents[1] / 'remarkable/cloud_rig.py'
        spec = importlib.util.spec_from_file_location('cloud_rig', path)
        self.rig = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.rig)
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.folder = Path(work.name) / 'fixture'
        self.binary = Path(work.name) / 'mock'
        self.binary.write_bytes(b'not an executable')
        self.rig.ROOT = self.folder
        self.rig.SOCKET = self.folder / 'run/cloud.sock'
        self.rig.SERVER = self.folder / 'rmfakecloud-x64'
        self.addCleanup(os.umask, os.umask(0o077))
        self.enterContext(patch.object(self.rig, 'namespace', return_value=[]))

    def prepare(self):
        with patch.object(self.rig, 'SERVER_SHA256', hashlib.sha256(self.binary.read_bytes()).hexdigest()):
            self.rig.prepare(self.binary)

    def test_wrong_release_never_replaces_a_verified_executable(self):
        self.prepare()
        previous = self.rig.SERVER.read_bytes()
        self.binary.write_bytes(b'invalid release')
        with self.assertRaisesRegex(SystemExit, 'Digest mismatch'):
            self.rig.prepare(self.binary)
        self.assertEqual(self.rig.SERVER.read_bytes(), previous)

    def test_an_overlong_private_socket_never_creates_an_installation(self):
        self.rig.SOCKET = self.folder / ('ø' * 54)
        with self.assertRaisesRegex(SystemExit, 'Home path too long'):
            self.prepare()
        self.assertFalse(self.folder.exists())

    def test_rootless_mode_stops_before_installation_if_uid_mapping_is_unavailable(self):
        rig = self.load('cloud_rig')
        with (patch.dict(os.environ, {rig.ROOTLESSKIT: '1'}),
              patch.object(os, 'getuid', return_value=1001), patch.object(os, 'getgid', return_value=1001),
              patch.object(rig.shutil, 'which', side_effect=lambda name: None if name == 'newgidmap' else name),
              patch.object(rig, 'ROOT', self.folder), patch.object(rig, 'SOCKET', self.rig.SOCKET),
              patch.object(sys, 'version_info', (3, 13)), patch.object(rig.platform, 'machine', return_value='x86_64'),
              self.assertRaisesRegex(SystemExit, 'uidmap')):
            rig.prepare(self.binary)
        self.assertFalse(self.folder.exists())

    def test_user_service_remembers_rootless_mode_and_refuses_an_unrequested_change(self):
        rig = self.rig
        with (patch.object(Path, 'home', return_value=self.folder), patch.object(rig, 'check_user_manager'),
              patch.object(rig, 'prepare'), patch.object(rig, 'status'), patch.object(subprocess, 'run') as run,
              patch.dict(os.environ, {rig.ROOTLESSKIT: '1'})):
            rig.install(self.binary)
            unit = self.folder / '.config/systemd/user' / rig.UNIT
            previous = unit.read_text()
            self.assertIn(f'Environment={rig.ROOTLESSKIT}=1', previous.splitlines())
            run.reset_mock()
            del os.environ[rig.ROOTLESSKIT]
            with self.assertRaisesRegex(SystemExit, 'Existing user unit differs'):
                rig.install(self.binary)
            run.assert_not_called()
            self.assertEqual(unit.read_text(), previous)

    def test_bridge_rejects_a_host_interface_before_starting_the_server_or_client(self):
        with (patch.object(self.rig.socket, 'if_nameindex', return_value=[(1, 'lo'), (2, 'eth0')]),
              patch.object(asyncio, 'create_subprocess_exec', new_callable=AsyncMock) as launch):
            for mode in ('client', 'server'):
                with self.assertRaisesRegex(SystemExit, 'isolated loopback'):
                    asyncio.run(self.rig.isolated(mode, []))
            launch.assert_not_awaited()

    def test_repeat_setup_keeps_private_rig_keys_and_library(self):
        self.prepare()
        keys = [self.folder / 'login.json', self.folder / 'jwt.key']
        before = [key.read_bytes() for key in keys]
        library = self.folder / 'data/root'
        library.write_text('synthetic root')
        self.prepare()
        self.assertTrue(before == [key.read_bytes() for key in keys])
        self.assertEqual(library.read_text(), 'synthetic root')
        self.assertTrue(all(key.stat().st_mode & 0o777 == 0o600 for key in keys))
        keys[1].unlink()
        with self.assertRaisesRegex(SystemExit, 'missing secrets'):
            self.prepare()
        self.assertFalse(keys[1].exists())

    def test_foreign_or_shared_directories_and_symbolic_links_are_refused(self):
        self.folder.mkdir()
        (self.folder / 'data').write_bytes(b'existing data')
        with self.assertRaisesRegex(SystemExit, 'unrelated directory'):
            self.prepare()
        self.folder.chmod(0o755)
        with self.assertRaisesRegex(SystemExit, 'owner-only'):
            self.prepare()
        moved = self.folder.rename(self.folder.with_name('moved'))
        moved.chmod(0o700)
        self.folder.symlink_to(moved)
        with self.assertRaisesRegex(SystemExit, 'owner-only'):
            self.prepare()
        self.assertEqual((moved / 'data').read_bytes(), b'existing data')

    def load(self, name):
        path = Path(self.rig.__file__).with_name(name + '.py')
        spec = importlib.util.spec_from_file_location(name, path)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        return module

    def provisioning(self):
        with patch.dict(sys.modules, cloud_rig=self.rig):
            sys.modules['postgres_rig'] = self.load('postgres_rig')
            sys.modules['check_cloud'] = self.load('check_cloud')
            return self.load('provision_rig')

    def mixed_checker(self):
        with patch.dict(sys.modules, cloud_rig=self.rig, postgres_rig=self.load('postgres_rig')):
            sys.modules['check_cloud'] = self.load('check_cloud')
            sys.modules['check_exports'] = self.load('check_exports')
            return self.load('check_mixed_edits')

    def test_failed_offline_proposal_keeps_notebook_path_and_diagnostics_private(self):
        check = self.mixed_checker()
        source = self.binary.with_name('private notebook.rmdoc')
        source.write_bytes(b'private typed text')
        error = subprocess.CalledProcessError(1, 'java', output=b'private ink', stderr=b'private text')
        args = ['check', '--distribution', 'server.zip', '--images', str(self.binary), str(source)]
        with (patch.object(sys, 'argv', args), patch.object(sys, 'path', sys.path.copy()),
              patch.object(check.logging, 'disable'), patch.object(check, 'client', return_value=self.folder),
              patch.object(check, 'IMAGE_SHA256', hashlib.sha256(self.binary.read_bytes()).hexdigest()),
              patch.object(sys, 'stdout', StringIO()) as out, patch.object(sys, 'stderr', StringIO()) as err,
              patch.object(check.subprocess, 'run', side_effect=error) as run,
              self.assertRaisesRegex(SystemExit, 'BLOCKED') as failure):
            check.main()
        self.assertNotIn('private', str(failure.exception) + out.getvalue() + err.getvalue())
        self.assertNotIn(str(source), run.call_args.args[0])
        self.assertTrue(run.call_args.kwargs['capture_output'])
        self.assertEqual(source.read_bytes(), b'private typed text')

    def test_offline_proposal_refuses_a_changed_input_even_after_the_reader_succeeds(self):
        check = self.mixed_checker()
        with (patch.object(check.subprocess, 'run'), patch.object(sys, 'stdout', StringIO()) as output,
              patch.object(check, 'check_pages', side_effect=lambda _: self.binary.write_bytes(b'replaced')),
              self.assertRaisesRegex(ValueError, 'input changed')):
            check.check_mixed_edits(self.folder, self.binary)
        self.assertNotIn('PASS', output.getvalue())

    def export_checker(self):
        with patch.dict(sys.modules, cloud_rig=self.rig, postgres_rig=self.load('postgres_rig')):
            sys.modules['check_cloud'] = self.load('check_cloud')
            return self.load('check_exports')

    def test_step_expectations_cover_every_edit_and_exclude_final_only_mode(self):
        check = self.export_checker()
        args = ['check', '--distribution', 'server.zip', '--expect-step', 'first.md',
                'baseline.rmdoc', 'first.rmdoc', 'second.rmdoc']
        for extra in ([], ['--expect', 'second.md'], ['--expect-step', 'second.md', '--expect-step', 'third.md']):
            with (self.subTest(extra=extra), patch.object(sys, 'argv', args + extra), patch.object(sys, 'stderr'),
                  patch.object(check, 'client', side_effect=AssertionError('started')), self.assertRaises(SystemExit) as error):
                check.main()
            self.assertEqual(2, error.exception.code)

    def test_ink_only_cannot_ignore_requested_markdown_validation(self):
        check = self.export_checker()
        args = ['check', '--distribution', 'server.zip', '--ink-only', 'before.rmdoc', 'after.rmdoc']
        for option in ('--source', '--expect', '--expect-step'):
            with (self.subTest(option=option), patch.object(sys, 'argv', args + [option, 'note.md']),
                  patch.object(sys, 'stderr'), patch.object(check, 'client', side_effect=AssertionError('started')),
                  self.assertRaises(SystemExit) as error):
                check.main()
            self.assertEqual(2, error.exception.code)

    def test_changing_an_intermediate_expectation_invalidates_a_successful_comparison(self):
        check = self.export_checker()
        first = self.binary.with_name('private first edit.md')
        first.write_bytes(b'original')

        def change(*args, **kwargs):
            first.write_bytes(b'changed')
            return subprocess.CompletedProcess(args, 0, b'PASS mapped readback', b'')

        with (patch.object(check.subprocess, 'run', side_effect=change) as run,
              patch.object(sys, 'stdout', StringIO()) as output, self.assertRaisesRegex(ValueError, 'input changed')):
            check.compare(self.folder, [self.binary] * 3, steps=[first, self.binary])
        self.assertNotIn(str(first), run.call_args.args[0])
        self.assertEqual('', output.getvalue())

    def test_postgres_worker_only_runs_in_its_own_disposable_library(self):
        with patch.dict(sys.modules, cloud_rig=self.rig, postgres_rig=self.load('postgres_rig')):
            check = self.load('check_cloud')
        common = ['cloud', '--distribution', str(self.binary), '--postgres', '/usr/lib/postgresql/18']
        for mode in (['--persistent'], ['--seed'], ['--rmfakecloud', str(self.binary), '--desktop-fixture', str(self.folder)]):
            with (self.subTest(mode=mode), patch.object(sys, 'argv', common + mode),
                  patch.object(sys, 'stderr'), patch.object(check, 'namespace', side_effect=AssertionError('started'))):
                with self.assertRaises(SystemExit) as error:
                    check.main()
                self.assertEqual(2, error.exception.code)
        self.assertFalse(self.folder.exists())

    def test_postgres_desktop_requires_both_a_local_package_and_an_isolated_browser_run(self):
        setup = self.provisioning()
        with patch.dict(sys.modules, postgres_rig=self.load('postgres_rig')):
            rig = self.load('check_rig')
        args = ['rig', '--distribution', str(self.binary), '--postgres-desktop']
        for module in (setup, rig):
            for extra in ([], ['--postgres', '/usr/lib/postgresql/18'], ['--evidence', str(self.folder)]):
                with (self.subTest(module=module.__name__, extra=extra), patch.object(sys, 'argv', args + extra),
                      patch.object(sys, 'stderr'), patch.object(subprocess, 'run', side_effect=AssertionError('started'))):
                    with self.assertRaises(SystemExit) as error:
                        module.main()
                    self.assertEqual(2, error.exception.code)
        self.assertFalse(self.folder.exists())

    def test_requested_browser_requires_evidence_and_a_supported_engine_before_setup(self):
        setup = self.provisioning()
        with patch.dict(sys.modules, postgres_rig=self.load('postgres_rig')):
            rig = self.load('check_rig')
        for module in (setup, rig, self.application()):
            for extra in (['--browser', 'webkit'], ['--browser', 'safari', '--evidence', str(self.folder)]):
                args = ['rig', '--distribution', str(self.binary), *extra]
                with (self.subTest(module=module.__name__, extra=extra), patch.object(sys, 'argv', args),
                      patch.object(sys, 'stderr'), patch.object(subprocess, 'run', side_effect=AssertionError('started'))):
                    with self.assertRaises(SystemExit) as error:
                        module.main()
                    self.assertEqual(2, error.exception.code)
        self.assertFalse(self.folder.exists())

    def test_upgrade_requires_a_disposable_desktop_and_never_opens_the_installed_library(self):
        setup = self.provisioning()
        with patch.dict(sys.modules, postgres_rig=self.load('postgres_rig')):
            rig = self.load('check_rig')
        app = self.application()
        args = ['rig', '--distribution', str(self.binary), '--upgrade-from', 'previous.zip']
        for module, extra in ((setup, ['--install']), (rig, []), (app, ['--evidence', str(self.folder)])):
            with (self.subTest(module=module.__name__), patch.object(sys, 'argv', args + extra),
                  patch.object(sys, 'stderr'), patch.object(subprocess, 'run', side_effect=AssertionError('started'))):
                with self.assertRaises(SystemExit) as error:
                    module.main()
                self.assertEqual(2, error.exception.code)
        with patch.object(sys, 'argv', [*args, '--evidence', str(self.folder), '--desktop-fixture', str(self.folder)]):
            with self.assertRaisesRegex(SystemExit, 'temporary library'):
                app.main()
        self.assertFalse(self.folder.exists())

    def test_upgrade_refuses_a_changed_or_identical_package_before_download_or_install(self):
        setup = self.provisioning()
        older = self.binary.with_name('old server.zip')
        self.binary.with_suffix('.sha256').write_text(hashlib.sha256(self.binary.read_bytes()).hexdigest())
        args = ['rig', '--distribution', str(self.binary), '--upgrade-from', str(older),
                '--check', '--evidence', str(self.folder), '--install']
        self.enterContext(patch.object(sys, 'argv', args))
        self.enterContext(patch.object(setup, 'prerequisites', side_effect=AssertionError('started')))
        self.enterContext(patch.object(sys, 'stderr', StringIO()))
        older.write_bytes(b'previous')
        checksum = older.with_suffix('.zip.sha256')
        with self.assertRaisesRegex(SystemExit, 'checksum'):
            setup.main()
        checksum.write_text(hashlib.sha256(older.read_bytes()).hexdigest())
        older.write_bytes(self.binary.read_bytes())
        with self.assertRaisesRegex(SystemExit, 'Digest mismatch'):
            setup.main()
        checksum.write_text(hashlib.sha256(older.read_bytes()).hexdigest())
        with self.assertRaisesRegex(SystemExit, 'different'):
            setup.main()
        self.assertFalse(self.folder.exists())

    def test_missing_webkit_prevents_downloads_and_install_even_when_chromium_is_available(self):
        setup = self.provisioning()
        app = self.application()
        args = ['rig', '--check', '--install', '--browser', 'webkit', '--evidence', str(self.folder)]

        def probe(command, message, *unused):
            if 'webkit' in command:
                raise SystemExit(message)

        with (patch.dict(sys.modules, check_application=app), patch.object(sys, 'argv', args),
              patch.object(setup, 'probe', side_effect=probe), patch.object(setup, 'check_user_manager'),
              patch.object(setup, 'environment', side_effect=AssertionError('started')),
              patch.object(setup.shutil, 'which', return_value='/jdk/bin/java'),
              patch.object(Path, 'is_dir', return_value=True), patch.object(os, 'access', return_value=True)):
            with self.assertRaisesRegex(SystemExit, 'webkit'):
                setup.main()
        self.assertFalse(self.folder.exists())

    def test_browser_packages_cannot_substitute_a_host_directory_or_a_linked_package_tree(self):
        app = self.application()
        browsers = self.folder / 'browsers'
        browsers.mkdir(parents=True)
        packages = self.folder / 'packages'
        (packages / 'usr/lib/x86_64-linux-gnu').mkdir(parents=True)
        (packages / 'usr/share').symlink_to('/usr/share')
        root = self.folder / 'checkout'
        (root / 'server/web/node_modules/@playwright/test').mkdir(parents=True)
        for prefix in ('/', str(browsers), str(packages)):
            with (self.subTest(prefix=prefix), patch.object(app.shutil, 'which', return_value='/node'),
                  patch.dict(os.environ, PLAYWRIGHT_BROWSERS_PATH=str(browsers),
                             DAGSVERK_RIG_BROWSER_PACKAGES=prefix),
                  patch.object(app, '__file__', str(root / 'scripts/remarkable/check_application.py'))):
                with self.assertRaisesRegex(SystemExit, 'package tree'):
                    app.browser_mounts('webkit')

    def test_instance_restore_requires_the_disposable_desktop_before_any_service_changes(self):
        setup = self.provisioning()
        with patch.dict(sys.modules, postgres_rig=self.load('postgres_rig')):
            rig = self.load('check_rig')
        app = self.application()
        args = ['rig', '--distribution', str(self.binary), '--instance-restore']
        for module, extra in ((setup, ['--install']), (rig, []), (app, ['--evidence', str(self.folder)])):
            with (self.subTest(module=module.__name__), patch.object(sys, 'argv', args + extra),
                  patch.object(sys, 'stderr'), patch.object(subprocess, 'run', side_effect=AssertionError('started'))):
                with self.assertRaises(SystemExit) as error:
                    module.main()
                self.assertEqual(2, error.exception.code)
        with patch.object(sys, 'argv', [*args, '--evidence', str(self.folder), '--desktop-fixture', str(self.folder)]):
            with self.assertRaisesRegex(SystemExit, 'temporary library'):
                app.main()
        self.assertFalse(self.folder.exists())

    def test_postgres_application_cannot_attach_a_worker_to_the_persistent_socket(self):
        app = self.application()
        args = ['app', '--distribution', str(self.binary), '--postgres', '/usr/lib/postgresql/18',
                '--evidence', str(self.folder)]
        self.enterContext(patch.object(app, 'namespace', side_effect=AssertionError('started')))
        with patch.object(sys, 'argv', args), patch.object(sys, 'stderr'):
            with self.assertRaises(SystemExit) as error:
                app.main()
            self.assertEqual(2, error.exception.code)
        with patch.object(sys, 'argv', [*args, '--desktop-fixture', str(self.folder)]):
            with self.assertRaisesRegex(SystemExit, 'temporary library'):
                app.main()
        self.assertFalse(self.folder.exists())

    def test_postgres_refuses_a_host_process_and_unrelated_or_incomplete_packages(self):
        fixture = self.load('postgres_rig')
        with patch.object(fixture.subprocess, 'run', side_effect=AssertionError('unexpected command')):
            with self.assertRaisesRegex(SystemExit, 'loopback-only'):
                fixture.isolated('18', [])
            self.folder.mkdir()
            for invalid in ('data', 'lib/postgresql/16', 'lib/postgresql/18'):
                with self.assertRaisesRegex(SystemExit, 'PostgreSQL'):
                    fixture.launcher(self.folder / invalid, self.folder)
            self.assertEqual([], list(self.folder.iterdir()))

    def test_postgres_preflight_failure_prevents_downloads_and_installation(self):
        setup = self.provisioning()
        self.enterContext(patch.object(sys, 'argv', ['provision', '--check', '--postgres', str(self.folder),
                                                    '--save-downloads', str(self.folder), '--install']))
        self.enterContext(patch.object(setup, 'check_user_manager'))
        self.enterContext(patch.object(setup, 'probe'))
        self.enterContext(patch.object(setup.shutil, 'which', return_value='/jdk/bin/java'))
        self.enterContext(patch.object(setup, 'urlopen', side_effect=AssertionError('unexpected download')))
        self.enterContext(patch.object(setup, 'install', side_effect=AssertionError('unexpected installation')))
        with self.assertRaisesRegex(SystemExit, 'PostgreSQL'):
            setup.main()
        self.assertFalse(self.folder.exists())

    def test_offline_setup_refuses_missing_or_changed_inputs_without_downloading(self):
        setup = self.provisioning()
        self.folder.mkdir()
        server = self.folder / 'rmfakecloud-x64'
        images = self.folder / 'images.zip'
        with patch.object(setup, 'urlopen', side_effect=AssertionError('unexpected download')):
            with self.assertRaisesRegex(SystemExit, 'Missing offline'):
                setup.obtain(self.folder, True)
            server.write_bytes(b'known server')
            images.write_bytes(b'known reader')
            setup.SERVER_SHA256 = hashlib.sha256(server.read_bytes()).hexdigest()
            setup.IMAGE_SHA256 = hashlib.sha256(images.read_bytes()).hexdigest()
            self.assertEqual((server, images), setup.obtain(self.folder, True))
            for path in (images, server):
                saved = path.read_bytes()
                path.write_bytes(b'changed')
                with self.assertRaisesRegex(SystemExit, 'Digest mismatch'):
                    setup.obtain(self.folder, True)
                path.write_bytes(saved)

    def test_reinstall_or_interrupted_setup_never_seeds_an_existing_library(self):
        setup = self.provisioning()
        with patch.object(setup.subprocess, 'run') as run:
            setup.install('python', 'distribution', 'server', 'images')
            self.assertEqual(1, sum('--seed' in call.args[0] for call in run.call_args_list))
            self.assertIn('--persistent', run.call_args.args[0])
            run.reset_mock()
            self.folder.mkdir()
            setup.install('python', 'distribution', 'server', 'images')
            self.assertFalse(any('--seed' in call.args[0] for call in run.call_args_list))
            self.assertIn('--persistent', run.call_args.args[0])

    def test_rehearsal_failure_cannot_install_or_restart_a_user_service(self):
        setup = self.provisioning()
        self.binary.with_suffix('.sha256').write_text(hashlib.sha256(self.binary.read_bytes()).hexdigest())
        self.enterContext(patch.object(sys, 'argv', ['provision', '--distribution', str(self.binary), '--install',
                                                    '--exports', str(self.folder)]))
        self.enterContext(patch.object(setup, 'prerequisites'))
        self.enterContext(patch.object(setup, 'obtain', return_value=('server', 'images')))
        self.enterContext(patch.object(setup, 'environment', return_value='python'))
        self.enterContext(patch.object(setup, 'wheels'))
        install = self.enterContext(patch.object(setup, 'install'))
        with patch.object(setup.subprocess, 'run', side_effect=[None, SystemExit('test failed')]):
            with self.assertRaisesRegex(SystemExit, 'test failed'):
                setup.main()
        install.assert_not_called()
        self.assertFalse(self.folder.exists())

    def test_render_copy_preserves_scene_and_asset_bytes_and_rejects_filename_collisions(self):
        with patch.dict(sys.modules, cloud_rig=self.rig):
            render = self.load('check_rendering')
        book = self.binary.with_suffix('.rmdoc')
        pages = [{'id': name, 'idx': {'value': name}} for name in ('b', 'a')]
        with ZipFile(book, 'x') as archive:
            archive.writestr('trip.content', json.dumps({'cPages': {'pages': pages}}))
            archive.writestr('trip/a.rm', b'first scene')
            archive.writestr('trip/b.rm', b'second scene')
            archive.writestr('trip/b/map.png', b'map')
        original = book.read_bytes()
        self.assertEqual([[], [hashlib.sha256(b'map').digest()]], render.prepare(book, self.folder))
        self.assertEqual(original, book.read_bytes())
        with ZipFile(self.folder) as rendered, ZipFile(book) as source:
            for path in ('trip.content', 'trip/a.rm', 'trip/b.rm'):
                self.assertEqual(source.read(path), rendered.read(path))
            self.assertEqual(source.read('trip/b/map.png'), rendered.read('trip/map.png'))
        with ZipFile(book, 'a') as archive:
            archive.writestr('trip/a/map.png', b'different map')
        with self.assertRaisesRegex(ValueError, 'Ambiguous'):
            render.prepare(book, self.folder.with_suffix('.copy'))

    def test_a_successful_render_cannot_silently_drop_a_native_block_or_picture(self):
        with patch.dict(sys.modules, cloud_rig=self.rig):
            render = self.load('check_rendering')
        report = dict(pages=1, skipped_blocks=1, refused_pages=0, unreadable_pages=0, links_dropped=0, missing_pages=0)
        svg = self.binary.with_suffix('.svg')
        svg.write_text('<svg><path/></svg>')
        with patch.object(subprocess, 'run') as run:
            for skipped, reason in ((1, 'Incomplete'), (0, 'picture')):
                report['skipped_blocks'] = skipped
                run.return_value.stdout = json.dumps(report)
                with self.assertRaisesRegex(ValueError, reason):
                    render.render(self.binary, self.folder, 1, svg, [hashlib.sha256(b'map').digest()])

    def test_export_set_excludes_unrelated_files_and_checksums_every_sample(self):
        setup = self.provisioning()
        generated = self.folder.with_name('generated')
        (generated / 'mixed').mkdir(parents=True)
        for name in setup.SAMPLES:
            (generated / name).write_bytes(name.encode())
        (generated / 'login.json').write_bytes(b'private')
        (generated / 'mixed/device').write_bytes(b'private')
        setup.save_exports(generated, self.folder, 'b' * 64)
        actual = {path.relative_to(self.folder).as_posix() for path in self.folder.rglob('*') if path.is_file()}
        self.assertEqual({
            'figures.rmdoc', 'first-edit.rmdoc', 'second-edit.rmdoc', 'inserted.rmdoc', 'removed.rmdoc',
            'checklist.rmdoc', 'checked.rmdoc', 'trail.rmdoc',
            'diagrams.rmdoc', 'diagrams-marked.rmdoc',
            'inline.rmdoc',
            'mixed/original.rmdoc', 'mixed/first-edit.rmdoc', 'mixed/second-edit.rmdoc',
        }, {name for name in actual if name.endswith('.rmdoc')})
        self.assertNotIn('login.json', actual)
        self.assertNotIn('mixed/device', actual)
        expected = set()
        for line in (self.folder / 'SHA256SUMS').read_text().splitlines():
            checksum, name = line.split('  ', 1)
            expected.add(name)
            self.assertEqual(checksum, hashlib.sha256((self.folder / name).read_bytes()).hexdigest())
        self.assertEqual(actual - {'SHA256SUMS'}, expected)
        self.assertEqual((self.folder / 'SERVER.sha256').read_text().split(), ['b' * 64, 'timekeeper-server.zip'])
        self.assertFalse(any(path.stat().st_mode & 0o077 for path in self.folder.rglob('*')))
        with self.assertRaises(FileExistsError):
            setup.save_exports(generated, self.folder, 'c' * 64)
        sample = generated / 'figures.rmdoc'
        sample.unlink()
        sample.symlink_to(generated / 'login.json')
        target = self.folder.with_name('other')
        with self.assertRaisesRegex(SystemExit, 'Incomplete synthetic'):
            setup.save_exports(generated, target, 'b' * 64)
        self.assertFalse(target.exists())

    def test_export_directory_must_be_new_and_separate_even_in_check_mode(self):
        setup = self.provisioning()
        dangling = self.folder.with_name('dangling')
        dangling.symlink_to(self.folder)
        for path, extra in ((self.binary, []), (dangling, []), (self.folder, ['--evidence', str(self.folder)]),
                            (self.folder, ['--offline', str(self.folder.parent)]),
                            (self.folder, ['--save-downloads', str(self.folder)])):
            with self.subTest(path=path, extra=extra), patch.object(setup, 'prerequisites') as check, \
                    patch.object(sys, 'argv', ['provision', '--check', '--exports', str(path), *extra]), \
                    patch.object(sys, 'stderr'), self.assertRaises(SystemExit) as error:
                setup.main()
            self.assertEqual(error.exception.code, 2)
            check.assert_not_called()
        self.assertFalse(self.folder.exists())

    def test_denied_network_namespace_stops_setup_before_creating_a_cache_or_contacting_upstream(self):
        setup = self.provisioning()
        self.binary.with_suffix('.sha256').write_text(hashlib.sha256(self.binary.read_bytes()).hexdigest())
        cache = self.folder / 'cache'
        self.enterContext(patch.object(sys, 'argv', ['provision', '--distribution', str(self.binary),
                                                     '--save-downloads', str(cache)]))
        self.enterContext(patch.object(setup, 'urlopen', side_effect=AssertionError('unexpected download')))
        self.enterContext(patch.object(setup, 'namespace', return_value=['bwrap', '--unshare-all']))
        error = subprocess.CalledProcessError(1, 'bwrap', output=b'private diagnostics')
        with patch.object(setup.subprocess, 'run', side_effect=error) as run:
            with self.assertRaisesRegex(SystemExit, 'network namespace') as failure:
                setup.main()
        self.assertNotIn('private diagnostics', str(failure.exception))
        self.assertEqual(run.call_count, 1)
        self.assertEqual(run.call_args.args[0][:2], ['bwrap', '--unshare-all'])
        self.assertFalse(cache.exists())

    def test_check_can_run_before_a_build_and_never_installs_or_downloads(self):
        setup = self.provisioning()
        exports = self.folder.with_name('exports')
        self.enterContext(patch.object(sys, 'argv', ['provision', '--check', '--install',
                                                     '--exports', str(exports),
                                                     '--save-downloads', str(self.folder)]))
        self.enterContext(patch.object(setup, 'probe'))
        self.enterContext(patch.object(setup.shutil, 'which', return_value='/jdk/bin/java'))
        manager = self.enterContext(patch.object(setup, 'check_user_manager'))
        self.enterContext(patch.object(setup, 'urlopen', side_effect=AssertionError('unexpected download')))
        self.enterContext(patch.object(setup, 'install', side_effect=AssertionError('unexpected installation')))
        self.enterContext(patch.object(setup.venv, 'EnvBuilder'))
        with patch.object(setup.subprocess, 'run', side_effect=AssertionError('unexpected command')):
            setup.main()
        manager.assert_called_once_with()
        self.assertFalse(self.folder.exists())
        self.assertFalse(exports.exists())

    def test_incomplete_python_installation_never_creates_a_download_directory(self):
        setup = self.provisioning()
        self.binary.with_suffix('.sha256').write_text(hashlib.sha256(self.binary.read_bytes()).hexdigest())
        self.enterContext(patch.object(sys, 'argv', ['provision', '--distribution', str(self.binary),
                                                     '--save-downloads', str(self.folder)]))
        self.enterContext(patch.object(setup, 'prerequisites'))
        self.enterContext(patch.object(setup, 'urlopen', side_effect=AssertionError('unexpected download')))
        with patch.object(setup.venv.EnvBuilder, 'create', side_effect=OSError('ensurepip unavailable')):
            with self.assertRaisesRegex(SystemExit, 'venv'):
                setup.main()
        self.assertFalse(self.folder.exists())

    def application(self):
        path = Path(self.rig.__file__).with_name('check_application.py')
        spec = importlib.util.spec_from_file_location('check_application', path)
        app = importlib.util.module_from_spec(spec)
        with patch.dict(sys.modules, cloud_rig=self.rig):
            spec.loader.exec_module(app)
        return app

    def test_desktop_worker_requires_a_disposable_home_and_its_own_socket(self):
        app = self.application()
        with tempfile.TemporaryDirectory(dir='/tmp', prefix='dv-rig-') as tmp:
            home = Path(tmp)
            directory = home / 'desktop'
            socket = home / '.local/share/dagsverk-rmfakecloud/run/cloud.sock'
            app.disposable(home, directory, socket)
            for invalid in ((Path.home(), directory, socket), (home, self.folder, socket),
                            (home, directory, self.rig.SOCKET)):
                with self.assertRaisesRegex(SystemExit, 'temporary library'):
                    app.disposable(*invalid)
            directory.symlink_to(self.folder)
            with self.assertRaisesRegex(SystemExit, 'temporary library'):
                app.disposable(home, directory, socket)

    def test_provider_restart_refuses_an_installed_socket_or_a_redirect_before_opening_the_package(self):
        app = self.application()
        with (tempfile.TemporaryDirectory(dir='/tmp', prefix='dv-rig-') as tmp,
              patch.object(sys, 'argv', ['application', '--distribution', str(self.binary), '--test-reconnect']),
              patch.object(app, 'namespace', side_effect=AssertionError('started'))):
            home = Path(tmp)
            with patch.object(Path, 'home', return_value=home):
                with self.assertRaisesRegex(SystemExit, 'temporary library'):
                    app.main()
                app.SOCKET = home / '.local/share/dagsverk-rmfakecloud/run/cloud.sock'
                (home / 'restart.sock').symlink_to(self.binary)
                with self.assertRaisesRegex(SystemExit, 'restart socket'):
                    app.main()

    def test_application_endpoint_refuses_other_destinations_before_tls(self):
        app = self.application()
        async def request(address, port):
            reader = asyncio.StreamReader()
            reader.feed_data(bytes([5, 2, 0, 2, 5, 1, 0, 1, *address]) + port.to_bytes(2))
            reader.feed_eof()
            writer = MagicMock(spec=asyncio.StreamWriter)
            with patch.object(app, 'forward', new_callable=AsyncMock) as forward:
                await app.fixture_connection(reader, writer, None)
                writer.close.assert_called_once()
                writer.start_tls.assert_not_called()
                forward.assert_not_awaited()

        asyncio.run(request((127, 0, 0, 1), 443))
        asyncio.run(request((192, 0, 2, 1), 8080))
