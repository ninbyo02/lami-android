# Sign in with ChatGPT — PC 認証プレビュー（P1）

対象: 実験機能。現行の Android、Codex bridge、既存の systemd unit、推論サービス、既存 Codex の設定や認証、PC 登録 QR には接続・変更しない。
準備設計は PR [#2829](https://github.com/ninbyo02/lami-android/pull/2829)。本機能は PC 上の単独 CLI で明示的に起動したときだけ利用可能。

## できること

- 公式 OSS Sign in with ChatGPT（SIWC）の動的クライアント登録と PC 上での OAuth 同意。戻り先は 127.0.0.1 の一時 listener、state / nonce / PKCE S256 を使用する。
- issuer、JWKS による RS256 署名、audience、expiry、nonce、本人の subject を確認。複数 account/client を区別し、同じ email でも混同しない。
- PC の `~/.config/lami-siwc/` の owner-only directory / file（0700 / 0600）へ保存。host ID を再利用し、credential rotation は flock + atomic replace で直列化する。既存 Codex credentials を読まない。署名検証に PyJWT と cryptography を使用。
- 保存済みアカウントの確認・選択、再認可、refresh、sign out / revocation。remote revoke を確認できない場合は局所的な消去と未確認を明示する。
- SIWC のアカウント専用モデル一覧を取得。Responses の固定無害文による **明示承認付き1回だけ** の smoke を用意。API key へフォールバックしない。

`authorized` は plan 利用 scope と未失効 token が存在するというローカル状態であり、利用資格・残量・特定モデルの利用可否・追加費用なしを保証しない。

## 手順（対象PC上で、利用者が実行する場合のみ）

Linux PC のローカルブラウザーが必要。初回は ChatGPT 本人による同意が必要。Android の画面からのログインや、別ホストへの資格情報転送には対応しない。

まず独立した仮想環境へ任意依存を導入する。既存 bridge インストーラは変更していない。

```sh
python3 -m venv ~/.local/share/lami-siwc-venv
~/.local/share/lami-siwc-venv/bin/python -m pip install -r tools/codex_bridge/requirements-siwc.txt
```

以下では同じ venv の Python を使用する。

```sh
~/.local/share/lami-siwc-venv/bin/python tools/codex_bridge/siwc_cli.py status
~/.local/share/lami-siwc-venv/bin/python tools/codex_bridge/siwc_cli.py --enable-preview sign-in --new
```

ブラウザーで実際の LAMI 登録名、アカウント、workspace、同意内容を確認する。同意を拒否する選択も可能。status には opaque account ref と email / 状態だけを表示する。access、refresh、ID token、client_id は表示しない。状態確認は通信しない。
既存 account で再認可するときは `--account <ref>`（必要なら `--consent`）を指定する。初回では `--new` を指定する。
token refresh は公式 token endpoint だけを使用する。期限近くの models / smoke では必要に応じて更新を行う。他の課金認証へ切り替えない。

```sh
~/.local/share/lami-siwc-venv/bin/python tools/codex_bridge/siwc_cli.py --enable-preview models --account '<ref>'
```

**次のコマンドは実際に ChatGPT プランの利用枠（または利用可能なクレジット）を消費し得る。承認と利用条件確認が必要。** 利用者が対象アカウントとカタログの model slug を選び、利用してよい場合だけ実行する。入力は固定の短文、tool / repo / 任意 prompt は送らない。1回だけ推論し、完了イベントと期待する応答の一致を確認する。上限エラー時はその実行を停止し、設定の利用状況を確認してから判断する。自動で繰り返さない。

```sh
~/.local/share/lami-siwc-venv/bin/python tools/codex_bridge/siwc_cli.py --enable-preview smoke --account '<ref>' --model '<slug>' --confirm-plan-usage
```

ログアウト:

```sh
~/.local/share/lami-siwc-venv/bin/python tools/codex_bridge/siwc_cli.py sign-out --account '<ref>'
```

remote_revocation_confirmed=false の場合、ローカル token は消去済みでも、ChatGPT 設定からのアプリ切断が必要になり得る。資格情報ファイルは手動でコピーや表示しない。

## セキュリティ上の残事項

本実装は OAuth の PC-side 認可と単独 smoke に限定しており **Codex app-server、Android、Task、shell tools には未接続**。owner-only file と flock は同一 UID の悪意ある process からの読取りを防がない。現行 Landlock は書込みだけを制限するため、秘密情報を読める既存 bridge worker に資格情報を渡してはならない。credential store、trusted inference runtime、untrusted tools の読み取り・process・network 境界が P2 で実証されるまでは、クラウドモデルによるツール実行を有効化しない。

ID token hint は argv / ブラウザー起動経路に残さないよう送信しない。公式許容の account selector を使用する。OpenAI の preview 仕様が変わった場合、対象外・未知形式を拒否し自動フォールバックしない。モデルカタログが返ることだけで推論が利用可能とみなさない。API key 無料特典や data-sharing の無料枠は本機能の対象外。
有料配布、遠隔ホスト提供等は適用条件を確認する。

## テスト

```sh
cd tools/codex_bridge
python -m py_compile siwc_auth.py siwc_cli.py
python -m unittest -v test_siwc
```

2026-12-17 の作業用 Linux / Python 3.12.16 環境で、偽の token/JWKS、loopback callback、mock HTTP/SSE による27件に成功。実サービスへの認可、推論、アカウントの資格・残量、実機・ADB・ユーザーPC設定変更、Codex tool sandbox は未検証。CI は mock テストだけを実行する。
既存の bridge module は変更していない。

公式資料:
- https://developers.openai.com/siwc/token-sharing-open-source/sign-in
- https://developers.openai.com/siwc/token-sharing-open-source/profiles-and-sessions
- https://developers.openai.com/siwc/token-sharing-open-source/models-and-inference
- https://developers.openai.com/siwc/token-sharing-open-source/token-reference
- https://developers.openai.com/siwc/token-sharing-open-source/errors-and-recovery
- https://developers.openai.com/siwc/token-sharing-open-source/preview-limitations
