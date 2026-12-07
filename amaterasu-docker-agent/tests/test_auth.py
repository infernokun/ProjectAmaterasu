import os
import ssl
import stat
import tempfile
import unittest

from aiohttp.test_utils import TestClient, TestServer

from agent import auth, tls
from agent.config import Config
from agent.server import create_app

TOKEN = "test-token-not-a-secret"


class TokenTest(unittest.TestCase):
    def test_generated_once_with_mode_600(self):
        with tempfile.TemporaryDirectory() as directory:
            config = Config(config_dir=directory)
            first = auth.load_token(config)
            mode = stat.S_IMODE(os.stat(os.path.join(directory, "token")).st_mode)
            self.assertEqual(0o600, mode)
            self.assertGreaterEqual(len(first), 32)
            self.assertEqual(first, auth.load_token(config))

    def test_env_and_file_win(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, "t")
            with open(path, "w") as file:
                file.write("from-file\n")
            self.assertEqual("from-env", auth.load_token(Config(config_dir=directory, token="from-env")))
            self.assertEqual("from-file", auth.load_token(Config(config_dir=directory, token_file=path)))
            self.assertFalse(os.path.exists(os.path.join(directory, "token")))

    def test_matches(self):
        self.assertTrue(auth.matches("abc", "abc"))
        self.assertFalse(auth.matches("abd", "abc"))
        self.assertFalse(auth.matches(None, "abc"))


class TlsTest(unittest.TestCase):
    def test_generated_certificate_is_kept(self):
        with tempfile.TemporaryDirectory() as directory:
            config = Config(config_dir=directory, listen="192.168.10.11", tls_sans=["lab-1.local"])
            cert, key = tls.ensure(config)
            self.assertEqual(0o600, stat.S_IMODE(os.stat(key).st_mode))
            fingerprint = tls.fingerprint(cert)
            self.assertEqual(32, len(fingerprint.split(":")))
            self.assertEqual((cert, key), tls.ensure(config))
            self.assertEqual(fingerprint, tls.fingerprint(cert))
            self.assertIsInstance(tls.context(cert, key), ssl.SSLContext)


class AuthMiddlewareTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.directory = tempfile.TemporaryDirectory()
        app = create_app(Config(data_dir=self.directory.name, config_dir=self.directory.name), TOKEN)
        self.client = TestClient(TestServer(app))
        await self.client.start_server()

    async def asyncTearDown(self):
        await self.client.close()
        self.directory.cleanup()

    async def test_healthz_is_open(self):
        response = await self.client.get("/healthz")
        self.assertEqual(200, response.status)

    async def test_missing_or_wrong_token(self):
        for headers in ({}, {"Authorization": "Bearer nope"}, {"Authorization": TOKEN}, {"Authorization": "Basic x"}):
            with self.subTest(headers):
                response = await self.client.get("/v1/labs/p1", headers=headers)
                self.assertEqual(401, response.status)
                body = await response.json()
                self.assertEqual("unauthorized", body["error"]["code"])
                self.assertNotIn(TOKEN, await response.text())

    async def test_right_token_reaches_the_handler(self):
        headers = {"Authorization": f"Bearer {TOKEN}"}
        response = await self.client.get("/v1/labs/Bad..Id", headers=headers)
        self.assertEqual(400, response.status)
        self.assertEqual("bad_request", (await response.json())["error"]["code"])

    async def test_websocket_subprotocol_token(self):
        headers = {"Sec-WebSocket-Protocol": f"{auth.SUBPROTOCOL_PREFIX}{TOKEN}"}
        response = await self.client.get("/v1/labs/Bad..Id", headers=headers)
        self.assertEqual(400, response.status)

    async def test_structured_errors(self):
        headers = {"Authorization": f"Bearer {TOKEN}"}
        response = await self.client.get("/v1/nothing", headers=headers)
        self.assertEqual(404, response.status)
        self.assertEqual("not_found", (await response.json())["error"]["code"])
        response = await self.client.put("/v1/labs/p1", data="{not json", headers=headers)
        self.assertEqual(400, response.status)
        response = await self.client.put("/v1/labs/p1", json={"compose": "services:\n  a:\n    image: x\n    privileged: true\n"},
                                         headers=headers)
        # Ownership is checked with docker first when there is a daemon; without one it is a docker_error
        self.assertIn(response.status, (422, 502))


if __name__ == "__main__":
    unittest.main()
