import asyncio
import json
from pathlib import Path
import tempfile
import unittest

try:
    import asyncssh
except ModuleNotFoundError:
    raise unittest.SkipTest("SSH gateway dependencies are optional") from None

from ssh_gateway import Connection, KEY_ALGORITHM, PairingState, SETUP_COMMAND, service_manifest


class SshGatewayTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.state = PairingState(Path(self.directory.name))
        self.key = self.state.host_key()
        self.client = asyncssh.generate_private_key(KEY_ALGORITHM, comment="LAMI Android")
        self.code = self.state.new_code()
        self.known_hosts = ([self.key.convert_to_public()], [], [])

        async def respond(reader, writer):
            try:
                await reader.readexactly(1)
                writer.write(str(writer.get_extra_info("sockname")[1]).encode())
                await writer.drain()
            finally:
                writer.close()
                await writer.wait_closed()

        self.targets = []
        for _ in range(2):
            server = await asyncio.start_server(respond, "127.0.0.1", 0)
            self.targets.append(server.sockets[0].getsockname()[1])
            self.addAsyncCleanup(self.close_server, server)

        self.ssh = await asyncssh.listen(
            "127.0.0.1", 0, server_host_keys=[self.key], encoding=None,
            server_factory=lambda: Connection(
                self.state, b'{"version":1}', dict.fromkeys(self.targets, "127.0.0.1"),
            ),
        )
        self.addAsyncCleanup(self.close_server, self.ssh)

    @staticmethod
    async def close_server(server):
        server.close()
        await server.wait_closed()

    def connect(self, username, **options):
        options.setdefault("known_hosts", self.known_hosts)
        return asyncssh.connect("127.0.0.1", self.ssh.get_port(), username=username, encoding=None, **options)

    async def read_port(self, conn, port):
        reader, writer = await conn.open_connection("127.0.0.1", port, encoding=None)
        writer.write(b"x")
        self.assertEqual(int(await asyncio.wait_for(reader.read(), 3)), port)
        writer.close()

    async def test_pair_once_and_forward_multiple_services_after_public_key_reconnect(self):
        with self.assertRaises(asyncssh.PermissionDenied):
            async with self.connect("lami", client_keys=[self.client]):
                self.fail("An unregistered device key was accepted")

        public = self.client.export_public_key()
        async with self.connect("enroll", password=self.code) as conn:
            with self.assertRaises(asyncssh.ChannelOpenError):
                await conn.open_connection("127.0.0.1", self.targets[0])
            setup = await conn.run(SETUP_COMMAND, input=public, check=True)
            self.assertEqual(json.loads(setup.stdout), {"version": 1})
            await asyncio.gather(*(self.read_port(conn, port) for port in self.targets))
            with self.assertRaises(asyncssh.ChannelOpenError):
                await conn.open_connection("127.0.0.1", 1)
            with self.assertRaises(asyncssh.ChannelOpenError):
                await conn.run("id")

        with self.assertRaises(asyncssh.PermissionDenied):
            async with self.connect("enroll", password=self.code):
                self.fail("The pairing code could be replayed")

        async with self.connect("lami", client_keys=[self.client]) as conn:
            await asyncio.gather(*(self.read_port(conn, port) for port in self.targets))
        self.assertTrue(self.state.revoke(self.client.get_fingerprint()))
        with self.assertRaises(asyncssh.PermissionDenied):
            async with self.connect("lami", client_keys=[self.client]):
                self.fail("The revoked device key could still reconnect")

    async def test_host_key_mismatch_refuses_enrollment(self):
        other_key = asyncssh.generate_private_key(KEY_ALGORITHM).convert_to_public()
        with self.assertRaises(asyncssh.HostKeyNotVerifiable):
            async with self.connect("enroll", password=self.code, known_hosts=([other_key], [], [])):
                self.fail("The PC presented a different host key")
        self.assertTrue(self.state.accepts_code(self.code))


class SshManifestTest(unittest.TestCase):
    def test_discover_local_native_ollama_and_preserve_the_bridge_alias(self):
        base = "http://127.0.0.1:11434/v1"
        manifest, routes = service_manifest({
            "token": "example-only",
            "sources": {
                "ollama": {"base_url": base, "client_base_urls": [base]},
                "openai_compatible": {"base_url": "https://example.com/v1"},
            },
        }, "192.168.1.77", "PC")
        self.assertEqual(routes, {18081: "127.0.0.1", 11434: "127.0.0.1"})
        self.assertEqual(json.loads(manifest)["services"], [
            {"port": 11434, "path": "/", "key": "", "provider": "ollama", "codex_url": base},
        ])
