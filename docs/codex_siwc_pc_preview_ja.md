# Sign in with ChatGPT のPC認証プレビュー

対象: 実験機能。現行の Android、Codex bridge、既存の systemd unit、推論サービス、既存 Codex の設定や認証、PC 登録 QR には接続・変更しない。
準備設計は PR [#2829](https://github.com/ninbyo02/lami-android/pull/2829)。本機能は PC 上の単独 CLI で明示的に起動したときだけ利用可能。

## できること

- 公式 OSS Sign in with ChatGPT（SIWC）の動的クライアント登録と PC 上での OAuth 同意。戻り先は 127.0.0.1 の一時 listener、state / nonce / PKCE S256 を使用する。
- issuer、JWKS による RS256 署名、audience、expiry、nonce、本人の subject を確認。複数 account/client を区別し、同じ email でも混同しない。
- P2Bでは専用UIDの `/var/lib/lami-siwc/credentials/` の owner-only directory / file（0700 / 0600）に保存する構成へ変更。host ID を再利用し、credential rotation は flock + atomic replace で直列化する。既存 Codex credentials を読まない。署名検証に PyJWT と cryptography を使用。
- 保存済みアカウントの確認・選択、再認可、refresh、sign out / revocation。remote revoke を確認できない場合は局所的な消去と未確認を明示する。
- SIWC のアカウント専用モデル一覧を取得。Responses の固定無害文による **明示承認付き1回だけ** の smoke を用意。API key へフォールバックしない。

`authorized` は plan 利用 scope と未失効 token が存在するというローカル状態であり、利用資格・残量・特定モデルの利用可否・追加費用なしを保証しない。

## 専用アカウントでの起動

PCの管理者が `lami-siwc` 専用UIDと `/var/lib/lami-siwc`（専用UID所有、0700）を用意し、
信頼済みのCLIコードと `requirements-siwc.txt` を入れた仮想環境をroot所有のディレクトリへ配備します。
[資格情報の分離手順](codex_siwc_p2b_identity_and_tool_boundary_ja.md) に従い、既存bridgeの実行UIDから専用の保存先を読めないことを合成データで確認します。

確認後、管理者は `/etc/lami-siwc/worker-user` に既存bridgeのOSユーザー名を末尾改行付きの1行で記録します。
ディレクトリとファイルはrootが所有し、グループとその他のユーザーへの書き込み権限を外します。
認証・更新・モデル取得時にはこの設定、専用UID、固定の保存先を検証します。

信頼済みコードを `/usr/local/lib/lami-siwc` に配置した場合の実行例です。
既存bridgeのOSユーザー名に合わせて `BRIDGE_USER` を指定します。

```sh
sudo -u lami-siwc -H /usr/local/lib/lami-siwc/venv/bin/python -Es \
  /usr/local/lib/lami-siwc/siwc_cli.py --worker-user BRIDGE_USER --enable-preview sign-in --new
```

表示された認可リンクを同じPCのブラウザーで開き、ChatGPTの画面で同意します。
コールバックは `127.0.0.1` に戻ります。発行済みの資格情報は専用UIDのストアに保存されます。
[OpenAIのサインイン仕様](https://developers.openai.com/siwc/token-sharing-open-source/sign-in)

同じCLIの `status` でアカウント参照を確認し、`select --account` で選択できます。
`--enable-preview` を付けた `models --account` はアカウントのモデル一覧を表示します。
`sign-out --account` はアクセス取り消しを試みて端末の資格情報を消去します。
旧P1の認証がある場合は、旧ストアを管理者が個別に取り扱ってください。

固定の短文を使う試験は `--enable-preview smoke --account REF --model SLUG --confirm-plan-usage` で明示的に実行します。
実行時にChatGPTの利用枠またはクレジットを消費する場合があります。
Androidの開発実行経路を有効にするには、別途ツール実行時の資格情報分離を検証する必要があります。

## セキュリティ上の残事項

本実装は OAuth の PC-side 認可と単独 smoke に限定しており **Codex app-server、Android、Task、shell tools には未接続**。owner-only file と flock は同一 UID の悪意ある process からの読取りを防がない。PCの専用UIDが認証の保存と利用を担当し、既存bridge workerは別のUIDで動作する。credential store、trusted inference runtime、untrusted tools の読み取り・process・network 境界が P2 で実証されるまでは、クラウドモデルによるツール実行を有効化しない。

ID token hint は argv / ブラウザー起動経路に残さないよう送信しない。公式許容の account selector を使用する。OpenAI の preview 仕様が変わった場合、対象外・未知形式を拒否し自動フォールバックしない。モデルカタログが返ることだけで推論が利用可能とみなさない。API key 無料特典や data-sharing の無料枠は本機能の対象外。
有料配布、遠隔ホスト提供等は適用条件を確認する。

## テスト

```sh
cd tools/codex_bridge
python -m py_compile siwc_auth.py siwc_cli.py siwc_identity_boundary.py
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
