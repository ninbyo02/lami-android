import json
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path
import tempfile
import threading
import time
import unittest
from unittest.mock import patch
import uuid
import http.client

import server
from execution import BridgeError
from link_test_payment import LinkTestPayments


class FakeLink(LinkTestPayments):
    def __init__(self, database):
        super().__init__(database, {})
        self.calls = []
        self.requests = {}
        self.result_lost = False

    def cli(self, *args):
        self.calls.append(args)
        if args[:2] == ("user-info", "retrieve"):
            return [{"address": {"country": "JP"}, "email": "private@example.com"}]
        if args[:2] == ("payment-methods", "list"):
            return [
                {"type": "CARD", "id": "card_1", "card_details": {"brand": "visa", "last4": "6607"}},
                {"type": "CARD", "id": "card_2", "card_details": {"brand": "jcb", "last4": "1234"},
                 "capabilities": {"agentic_payments": {"eligible": False}}},
            ]
        if args[:2] == ("spend-request", "create"):
            key = args[args.index("--idempotency-key") + 1]
            link_id = "lsrq_" + key.replace("-", "")
            if link_id not in self.requests:
                self.requests[link_id] = {"id": link_id, "status": "pending_approval", "currency": "jpy",
                                          "amount": int(args[args.index("--amount") + 1]), "credential_type": "card",
                                          "approval_url": f"https://app.link.com/activity/approve/{link_id}",
                                          "created_at": datetime.fromtimestamp(time.time(), timezone.utc).isoformat()}
            if self.result_lost:
                self.result_lost = False
                raise BridgeError("response lost")
            return [self.requests[link_id].copy()]
        if args[:2] == ("spend-request", "retrieve"):
            value = self.requests[args[2]].copy()
            if "--output-file" in args:
                path = Path(args[args.index("--output-file") + 1])
                path.write_text(json.dumps({"card": {"number": "4000009990001984", "cvc": "123", "exp_month": 12, "exp_year": 2028}}))
            return [value]
        if args[:2] == ("spend-request", "cancel"):
            self.requests[args[2]]["status"] = "canceled"
            return self.requests[args[2]].copy()
        raise AssertionError("Unexpected CLI arguments")


class LinkTestPaymentTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.link = FakeLink(Path(self.directory.name) / "sessions.sqlite3")
        self.key = str(uuid.uuid4())

    def create(self, **overrides):
        payload = {"action": "create", "request_id": self.key, "amount": 100, "card_id": "card_1", **overrides}
        return self.link.dispatch("chat-a", payload)

    def status(self):
        return self.link.dispatch("chat-a", {"action": "status", "request_id": self.key})

    def test_only_test_mode_and_masked_cards_and_one_credential_check(self):
        setup = self.link.dispatch("chat-a", {"action": "setup"})
        self.assertEqual("JP", setup["country"])
        self.assertNotIn("private@example.com", json.dumps(setup))
        self.assertFalse(setup["cards"][1]["eligible"])
        with self.assertRaises(BridgeError):
            self.create(card_id="card_2")
        receipt = self.create()
        args = next(call for call in self.link.calls if call[:2] == ("spend-request", "create"))
        self.assertIn("--test", args)
        self.assertNotIn("--approve", args)
        self.assertEqual("jpy", args[args.index("--currency") + 1])
        self.assertEqual("card_1", args[args.index("--payment-method-id") + 1])
        self.assertEqual("pending_approval", receipt["status"])
        self.assertTrue(receipt["test_mode"])
        self.assertEqual(receipt, self.create())
        self.assertEqual(1, sum(call[:2] == ("spend-request", "create") for call in self.link.calls))
        next(iter(self.link.requests.values()))["status"] = "approved"
        approved = self.status()
        self.assertTrue(approved["credential_verified"])
        self.assertNotIn("4000009990001984", json.dumps(approved))
        self.assertNotIn("cvc", json.dumps(approved))
        self.status()
        credential_calls = [call for call in self.link.calls if "--output-file" in call]
        self.assertEqual(1, len(credential_calls))
        credential_file = Path(credential_calls[0][credential_calls[0].index("--output-file") + 1])
        self.assertFalse(credential_file.exists())

    def test_recover_lost_response_and_reject_cross_chat_or_live_fields(self):
        self.link.result_lost = True
        with self.assertRaises(BridgeError):
            self.create()
        latest = self.link.dispatch("chat-a", {"action": "setup"})["latest"]
        self.assertEqual("unconfirmed", latest["status"])
        self.assertEqual(self.key, latest["request_id"])
        with self.assertRaises(BridgeError):
            self.create(request_id=str(uuid.uuid4()))
        with self.assertRaises(BridgeError):
            self.create(test=False)
        with self.assertRaises(BridgeError):
            self.link.dispatch("chat-b", {"action": "status", "request_id": self.key})
        self.assertEqual("pending_approval", self.create()["status"])
        self.assertEqual(1, len(self.link.requests))

    def test_expired_approval_is_not_reused_and_previous_request_is_canceled(self):
        first = self.create()
        with patch("link_test_payment.time.time", return_value=first["approval_deadline"] + 1):
            self.assertEqual("expired", self.status()["status"])
            self.key = str(uuid.uuid4())
            replacement = self.create()
        self.assertNotEqual(first["request_id"], replacement["request_id"])
        self.assertEqual(2, len(self.link.requests))
        self.assertEqual("canceled", next(iter(self.link.requests.values()))["status"])

    def test_http_route_requires_connection_key_and_conversation(self):
        config = {"state_dir": self.directory.name, "workspace": self.directory.name, "token": "test-secret-" * 4}
        bridge = server.Bridge(config)
        bridge.link_test = self.link
        with server.ThreadingHTTPServer(("127.0.0.1", 0), server.Handler) as httpd:
            httpd.bridge = bridge
            thread = threading.Thread(target=httpd.serve_forever, daemon=True)
            thread.start()
            try:
                for headers, expected in (
                    ({"Content-Type": "application/json"}, 401),
                    ({"Authorization": "Bearer " + config["token"]}, 400),
                    ({"Authorization": "Bearer " + config["token"], "X-LAMI-Conversation": "chat-a"}, 200),
                ):
                    with closing(http.client.HTTPConnection(*httpd.server_address, timeout=4)) as connection:
                        connection.request("POST", "/v1/link-test-payment", json.dumps({"action": "setup"}), headers)
                        response = connection.getresponse()
                        self.assertEqual(expected, response.status)
                        value = json.loads(response.read())
                        if expected == 200:
                            self.assertTrue(value["test_mode"])
            finally:
                httpd.shutdown()
                thread.join()

    def test_opaque_conversation_keeps_the_existing_test_request_without_creating_another(self):
        old = server.conversation_key("lami:a1b2c3d4e5f60718:7")
        new = server.conversation_key("lami-chat-v2:cc57af0a-7307-4bcb-9e8c-ac1f9c943a7d")
        create = {"action": "create", "request_id": self.key, "amount": 100, "card_id": "card_1"}
        receipt = self.link.dispatch(old, create)
        with self.assertRaises(BridgeError):
            self.link.dispatch(new, {"action": "status", "request_id": self.key})
        self.assertEqual(receipt, self.link.dispatch(new, {"action": "setup"}, legacy_conversation=old)["latest"])
        self.assertEqual(receipt, self.link.dispatch(new, create, legacy_conversation=old))
        self.assertEqual(1, sum(call[:2] == ("spend-request", "create") for call in self.link.calls))
