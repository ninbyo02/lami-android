"""Link CLI-backed, test-mode-only payment requests owned by a LAMI conversation."""
from __future__ import annotations

from contextlib import closing
from datetime import datetime
import json
import os
from pathlib import Path
import re
import sqlite3
import subprocess
import tempfile
import threading
import time
from urllib.parse import urlsplit
import uuid

from execution import BridgeError


APPROVAL_SECONDS = 30 * 60
MAX_YEN = 2_147_483_647
LINK_ID = re.compile(r"lsrq_[A-Za-z0-9]+")
METHOD_ID = re.compile(r"[A-Za-z0-9_-]{1,128}")
WAITING = {"pending_approval", "created", "requires_action", "unconfirmed"}


class LinkTestPayments:
    def __init__(self, database, config):
        self.database = Path(database)
        self.config = config
        self.lock = threading.RLock()
        with closing(self.connect()) as db, db:
            db.execute("""CREATE TABLE IF NOT EXISTS link_test_requests (
                request_id TEXT PRIMARY KEY, conversation TEXT NOT NULL,
                amount INTEGER NOT NULL, card_id TEXT NOT NULL, brand TEXT NOT NULL, last4 TEXT NOT NULL,
                link_id TEXT, deadline INTEGER NOT NULL, verified INTEGER NOT NULL DEFAULT 0
            )""")

    def connect(self):
        db = sqlite3.connect(self.database)
        db.row_factory = sqlite3.Row
        return db

    def cli(self, *args):
        cli = Path(self.config.get("cli", ""))
        auth = Path(self.config.get("auth_file", ""))
        if not cli.is_absolute() or not cli.is_file() or not auth.is_absolute() or not auth.is_file():
            raise BridgeError("PCでLink CLIにログインし、テスト決済の接続設定を確認してください。")
        env = os.environ.copy()
        for name in ("LINK_ACCESS_TOKEN", "LINK_REFRESH_TOKEN", "LINK_API_BASE_URL", "LINK_AUTH_BASE_URL", "LINK_NO_REFRESH"):
            env.pop(name, None)
        env["LINK_AUTH_FILE"] = str(auth)
        if self.config.get("node"):
            env["PATH"] = str(Path(self.config["node"]).parent) + os.pathsep + env.get("PATH", os.defpath)
        try:
            result = subprocess.run([str(cli), *args, "--format", "json"], cwd=auth.parent, env=env,
                                    stdin=subprocess.DEVNULL, capture_output=True, timeout=35, check=True)
            if len(result.stdout) > 512 * 1024:
                raise ValueError("oversized response")
            return json.loads(result.stdout)
        except (OSError, subprocess.SubprocessError, ValueError):
            # The CLI's output can include account information or credentials.
            raise BridgeError("Link CLIの応答を確認できませんでした。PCの接続・ログイン状態を確認してください。") from None

    @staticmethod
    def one(value):
        item = value[-1] if isinstance(value, list) and value else value
        if not isinstance(item, dict):
            raise BridgeError("Link CLIの応答形式が不正です。")
        return item

    def cards(self):
        value = self.cli("payment-methods", "list")
        if not isinstance(value, list):
            raise BridgeError("Linkの登録カード情報を取得できませんでした。")
        cards = []
        for item in value:
            if not isinstance(item, dict) or str(item.get("type", "")).lower() != "card":
                continue
            details = item.get("card_details") or item.get("card") or {}
            capability = (item.get("capabilities") or {}).get("agentic_payments") or {}
            card_id = item.get("id", "")
            brand, last4 = details.get("brand", ""), details.get("last4", "")
            if not isinstance(card_id, str) or not METHOD_ID.fullmatch(card_id):
                continue
            if not isinstance(brand, str) or not re.fullmatch(r"[A-Za-z0-9 _-]{1,25}", brand):
                continue
            if not isinstance(last4, str) or not re.fullmatch(r"[0-9]{4}", last4):
                continue
            cards.append({"id": card_id, "brand": brand, "last4": last4,
                          "is_default": item.get("is_default") is True,
                          "eligible": capability.get("eligible") is not False})
        return cards

    @staticmethod
    def request_key(value):
        if not isinstance(value, str):
            raise BridgeError("テスト要求IDが不正です。")
        try:
            if str(uuid.UUID(value)) == value:
                return value
        except ValueError:
            pass
        raise BridgeError("テスト要求IDが不正です。")

    def lookup(self, conversation, request_id=None, *, legacy_conversation=None):
        with closing(self.connect()) as db:
            if request_id is None:
                row = db.execute("SELECT * FROM link_test_requests WHERE conversation IN (?, ?) ORDER BY rowid DESC LIMIT 1",
                                 (conversation, legacy_conversation)).fetchone()
            else:
                row = db.execute("SELECT * FROM link_test_requests WHERE conversation IN (?, ?) AND request_id=?",
                                 (conversation, legacy_conversation, request_id)).fetchone()
        return row

    def dispatch(self, conversation, payload, *, legacy_conversation=None):
        action = payload.get("action")
        fields = {"setup": {"action"}, "status": {"action", "request_id"},
                  "cancel": {"action", "request_id"}, "create": {"action", "request_id", "amount", "card_id"}}
        if not isinstance(action, str) or action not in fields or set(payload) != fields[action]:
            raise BridgeError("テスト決済の依頼形式が不正です。")
        # Serialize use of the CLI and its rotating account token, including retries.
        with self.lock:
            if action == "setup":
                account = self.one(self.cli("user-info", "retrieve"))
                country = (account.get("address") or {}).get("country")
                country = country if isinstance(country, str) and re.fullmatch(r"[A-Z]{2}", country) else None
                latest = self.lookup(conversation, legacy_conversation=legacy_conversation)
                return {"test_mode": True, "country": country, "cards": self.cards(),
                        "latest": self.status(latest) if latest is not None else None}
            key = self.request_key(payload["request_id"])
            row = self.lookup(conversation, key, legacy_conversation=legacy_conversation)
            if action == "create":
                return self.create(conversation, key, payload["amount"], payload["card_id"], row,
                                   legacy_conversation=legacy_conversation)
            if row is None:
                raise BridgeError("このチャットのテスト要求が見つかりません。")
            if action == "cancel":
                if row["link_id"] is None:
                    raise BridgeError("作成結果が未確認です。同じ要求を再確認してから取り消してください。")
                value = self.one(self.cli("spend-request", "cancel", row["link_id"]))
                if value.get("status") != "canceled" or value.get("id") != row["link_id"]:
                    raise BridgeError("Linkの取り消し結果を確認できませんでした。")
            return self.status(row)

    def create(self, conversation, key, amount, card_id, row, *, legacy_conversation=None):
        if type(amount) is not int or not 1 <= amount <= MAX_YEN or not isinstance(card_id, str) or not METHOD_ID.fullmatch(card_id):
            raise BridgeError("テストする日本円の金額と登録カードを確認してください。")
        if row is not None:
            if row["amount"] != amount or row["card_id"] != card_id:
                raise BridgeError("同じテスト要求の金額・カードは変更できません。")
            if row["link_id"] is not None:
                return self.status(row)
        else:
            latest = self.lookup(conversation, legacy_conversation=legacy_conversation)
            if latest is not None:
                previous = self.status(latest)
                if previous["status"] in WAITING or (previous["status"] == "approved" and not previous["credential_verified"]):
                    raise BridgeError("前のテスト要求の状態を確認してから新しい要求を作成してください。")
                if previous["status"] == "expired":
                    # Link can still report pending_approval after the approval window expires.
                    canceled = self.one(self.cli("spend-request", "cancel", latest["link_id"]))
                    if canceled.get("id") != latest["link_id"] or canceled.get("status") != "canceled":
                        raise BridgeError("期限切れのテスト要求の取り消し結果を確認できませんでした。")
            card = next((item for item in self.cards() if item["id"] == card_id and item["eligible"]), None)
            if card is None:
                raise BridgeError("Linkで利用できる登録カードを選び直してください。")
            # Commit the intent before the external call. A retry uses exactly the same idempotency key.
            with closing(self.connect()) as db, db:
                db.execute("INSERT INTO link_test_requests VALUES (?, ?, ?, ?, ?, ?, NULL, ?, 0)",
                           (key, conversation, amount, card_id, card["brand"], card["last4"], int(time.time()) + APPROVAL_SECONDS))
        value = self.one(self.cli(
            "spend-request", "create", "--test", "--credential-type", "card",
            "--merchant-name", "Example Store (LAMI test)", "--merchant-url", "https://example.com",
            "--context", "LAMI integration test: simulate a purchase in Japanese yen using Link test mode. "
            "The cardholder requested this test. No merchant order or actual charge is intended.",
            "--payment-method-id", card_id, "--amount", str(amount), "--currency", "jpy",
            "--line-item", f"name:LAMI integration test,unit_amount:{amount},quantity:1",
            "--total", f"type:total,display_text:Test total,amount:{amount}",
            "--idempotency-key", key, "--request-approval"))
        link_id = value.get("id", "")
        if not isinstance(link_id, str) or not LINK_ID.fullmatch(link_id):
            raise BridgeError("Linkのテスト要求IDを確認できませんでした。")
        self.check_amount(value, amount, link_id)
        deadline = int(time.time()) + APPROVAL_SECONDS
        try:
            created = datetime.fromisoformat(value["created_at"].replace("Z", "+00:00"))
            if created.tzinfo is not None:
                deadline = int(created.timestamp()) + APPROVAL_SECONDS
        except (KeyError, TypeError, ValueError, AttributeError):
            pass
        with closing(self.connect()) as db, db:
            db.execute("UPDATE link_test_requests SET link_id=?, deadline=? WHERE request_id=?", (link_id, deadline, key))
        return self.status(self.lookup(conversation, key, legacy_conversation=legacy_conversation), value)

    @staticmethod
    def check_amount(value, amount, link_id):
        if (value.get("id") != link_id or value.get("amount") != amount or
                str(value.get("currency", "")).lower() != "jpy" or value.get("credential_type") != "card"):
            raise BridgeError("Linkのテスト要求の内容が一致しません。")

    @staticmethod
    def approval_url(value, link_id):
        candidate = value.get("approval_url")
        if not isinstance(candidate, str):
            return None
        url = urlsplit(candidate)
        if (url.scheme == "https" and url.netloc == "app.link.com" and not url.fragment and
                url.path == f"/activity/approve/{link_id}"):
            return candidate
        return None

    def status(self, row, value=None):
        response = {"test_mode": True, "request_id": row["request_id"], "amount": row["amount"], "currency": "jpy",
                    "card_id": row["card_id"], "brand": row["brand"], "last4": row["last4"],
                    "approval_deadline": row["deadline"], "credential_verified": bool(row["verified"])}
        link_id = row["link_id"]
        if link_id is None:
            return {**response, "status": "unconfirmed"}
        if value is None:
            value = self.one(self.cli("spend-request", "retrieve", link_id))
        self.check_amount(value, row["amount"], link_id)
        state = value.get("status")
        if state in {"created", "pending_approval"} and time.time() >= row["deadline"]:
            state = "expired"
        if state not in {"created", "pending_approval", "requires_action", "approved", "canceled", "expired", "failed", "declined", "rejected", "submitted"}:
            raise BridgeError("Linkのテスト要求の状態を確認できませんでした。")
        response["status"] = state
        if state in {"pending_approval", "created", "requires_action"}:
            response["approval_url"] = self.approval_url(value, link_id)
        if state == "approved" and not response["credential_verified"]:
            self.verify_test_credential(row)
            with closing(self.connect()) as db, db:
                db.execute("UPDATE link_test_requests SET verified=1 WHERE request_id=?", (row["request_id"],))
            response["credential_verified"] = True
        return response

    def verify_test_credential(self, row):
        # Retrieve the credential only after approval, into a short-lived private file on the PC.
        # Neither the credentials nor the account response are returned to Android or a language model.
        with tempfile.TemporaryDirectory(prefix="link-test-") as directory:
            path = Path(directory) / "card.json"
            value = self.one(self.cli("spend-request", "retrieve", row["link_id"], "--include", "card", "--output-file", str(path)))
            self.check_amount(value, row["amount"], row["link_id"])
            if value.get("status") != "approved":
                raise BridgeError("Linkの承認状態が変わりました。もう一度状態を確認してください。")
            try:
                if path.stat().st_size > 64 * 1024:
                    raise ValueError("oversized credential")
                saved = self.one(json.loads(path.read_text()))
                card = saved.get("card") or saved
                number = str(card.get("number", ""))
                if not re.fullmatch(r"[0-9]{13,19}", number) or not card.get("cvc") or not card.get("exp_month") or not card.get("exp_year"):
                    raise ValueError("incomplete credential")
            except (OSError, ValueError, TypeError, AttributeError):
                raise BridgeError("承認済みですがテスト用決済情報を確認できませんでした。") from None
