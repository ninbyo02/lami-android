import contextlib
import io
import json
from pathlib import Path
import stat
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import install
from registration import (
    DetectedService, discover_sources, read_backend_json, registration_bridge_url, registration_payload,
    registration_services,
)
from sources import resolve_source


class RegistrationTest(unittest.TestCase):
    def test_detects_multiple_servers_and_registers_actual_client_urls(self):
        host = "192.168.1.50"
        available = {
            "http://127.0.0.1:13305/api/v1", f"http://{host}:13305/api/v1",
            "http://127.0.0.1:11434/v1", f"http://{host}:11434",
            "http://127.0.0.1:8080/v1", f"http://{host}:8080/v1",
            "http://127.0.0.1:8765/v1",
            "http://127.0.0.1:8000/v1", f"http://{host}:8000/v1",
            "http://127.0.0.1:1234/v1", f"http://{host}:1234/v1",
        }
        sources = {"openai_compatible": {
            "base_url": "http://127.0.0.1:8765/v1", "client_base_urls": [f"http://{host}:8765/v1"],
            "api_key": "service-fixture", "responses_via_chat_models": ["model-a"],
        }}
        with (patch("registration.probe_models", side_effect=lambda url, _provider, _key: url in available),
              patch("registration.read_backend_json", return_value={"component": "yasakani-gpu-adapter"})):
            detected = discover_sources(sources, host)
        self.assertEqual(["lemonade", "ollama", "strata", "yasakani", "vllm", "lm_studio"],
                         [s.provider for s in detected])
        self.assertEqual([True, True, True, False, True, True], [s.lan_reachable for s in detected])
        self.assertEqual(f"http://{host}:11434", detected[1].url)
        self.assertEqual(f"http://{host}:8080/v1", detected[2].url)
        for service in detected[:4]:
            provider = "openai_compatible" if service.provider == "yasakani" else service.provider
            registered = resolve_source({"sources": sources}, {"model": "model-a", "lami_codex": {
                "provider": provider, "base_url": service.url,
            }})
            self.assertEqual(sources[provider]["base_url"], registered.base_url)
        self.assertNotIn("vllm", sources)
        self.assertNotIn("lm_studio", sources)
        self.assertEqual(["model-a"], sources["openai_compatible"]["responses_via_chat_models"])
        payload = json.loads(registration_payload("My PC", f"http://{host}:18081/v1", "t" * 64, detected))
        self.assertEqual("lami-pc-setup", payload["type"])
        self.assertEqual("service-fixture", payload["services"][3]["key"])
        self.assertNotIn("key", payload["services"][0])

    def test_a_models_endpoint_on_port_8765_needs_yasakani_identity_to_be_auto_added(self):
        def available(url, _provider, _key):
            return ":8765/" in url

        with (patch("registration.probe_models", side_effect=available),
              patch("registration.read_backend_json", return_value={"component": "another-server"})):
            self.assertEqual([], discover_sources({}, "192.168.1.50"))
        with (patch("registration.probe_models", side_effect=available),
              patch("registration.read_backend_json", return_value={"component": "yasakani-gpu-adapter"})):
            self.assertEqual(["yasakani"], [s.provider for s in discover_sources({}, "192.168.1.50")])

    def test_rerun_writes_a_private_qr_without_printing_the_connection_key(self):
        host = "192.168.1.50"
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory)
            config_dir = home / ".config/lami-codex-bridge"
            config_dir.mkdir(parents=True)
            token = "private-fixture-token-" * 3
            (config_dir / "config.json").write_text(json.dumps({"token": token, "port": 18681}))
            with (patch("install.Path.home", return_value=home),
                  patch("install.lan_address", return_value=host),
                  patch("install.shutil.which", return_value="/usr/bin/codex"),
                  patch("install.os.umask"),
                  patch("install.subprocess.run", return_value=subprocess.CompletedProcess([], 0)) as systemctl,
                  patch("registration.probe_models", side_effect=lambda url, _provider, _key: ":11434" in url),
                  patch.object(sys, "argv", ["install.py", "--bridge-url", f"https://{host}:443/v1"]),
                  contextlib.redirect_stdout(io.StringIO()) as printed):
                install.main()
            self.assertIn(f"http://{host}:18681", printed.getvalue())
            self.assertEqual(f"https://{host}:443/v1", json.loads((config_dir / "config.json").read_text())["registration_bridge_url"])
            self.assertNotIn(token, printed.getvalue())
            qr = config_dir / "setup-qr.png"
            self.assertTrue(qr.read_bytes().startswith(b"\x89PNG\r\n\x1a\n"))
            self.assertEqual(0o600, stat.S_IMODE(qr.stat().st_mode))
            systemctl.assert_any_call(["systemctl", "--user", "restart", "lami-codex-bridge.service"], check=True)

    def test_registration_uses_matching_tls_aliases_and_skips_plaintext_credentials(self):
        bridge_url = registration_bridge_url("https://pc.example/v1/")
        local = [
            DetectedService("strata", "http://127.0.0.1:8080/v1", "fixture-key", True),
            DetectedService("lemonade", "http://127.0.0.1:13305/api/v1", "", True),
        ]
        sources = {
            "strata": {"client_base_urls": ["http://pc.example:8080/v1", "https://pc.example:8443/v1"]},
            "lemonade": {"client_base_urls": ["http://pc.example:13305/api/v1", "https://other.example/api/v1"]},
        }
        selected = registration_services(bridge_url, local, sources)
        self.assertEqual([("strata", "https://pc.example:8443/v1")], [(item.provider, item.url) for item in selected])
        self.assertEqual("https://pc.example/v1", bridge_url)
        with self.assertRaises(ValueError):
            registration_bridge_url("http://pc.example/v1")

    def test_discovery_does_not_send_keys_to_plain_http_outside_loopback(self):
        with patch("registration.http.client.HTTPConnection") as connection:
            self.assertIsNone(read_backend_json("http://pc.local:8080/v1", "/v1/models", "fixture-key"))
        connection.assert_not_called()


if __name__ == "__main__":
    unittest.main()
