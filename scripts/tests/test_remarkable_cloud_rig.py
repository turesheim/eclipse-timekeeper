"""Exercise provisioning failure modes offline, without installing a unit or starting the server."""

import asyncio
import hashlib
import importlib.util
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import AsyncMock, MagicMock, patch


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

    def test_application_endpoint_refuses_other_destinations_before_tls(self):
        path = Path(self.rig.__file__).with_name('check_application.py')
        spec = importlib.util.spec_from_file_location('check_application', path)
        app = importlib.util.module_from_spec(spec)
        with patch.dict(sys.modules, cloud_rig=self.rig):
            spec.loader.exec_module(app)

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
