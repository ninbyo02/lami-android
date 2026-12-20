# LAMIのHugging Face配布準備

配布先はGitHubと同じ `ninbyo02` です。このディレクトリには公開候補のカタログ、モデルカード、ライセンスを置いています。Light5とLayaは公開準備中です。 [Hugging Faceのプロフィール](https://huggingface.co/ninbyo02)

利用者向けの入口は[モデルのセットアップ](../../docs/model-setup.md)です。

Light5は通常設定から配布フォルダ／ZIPを取り込み、試聴して適用できます。GPU・NPU追加データも同じ画面で扱い、固定したファイルのサイズ・SHA-256で照合します。Hugging Faceからの自動取得はまだ行いません。Layaのモデル取り込みはDebug版のみで、別途必要な実行ランタイムは導入しません。

## 配布カード

| カード | 公開時の置き場所と内容 |
| --- | --- |
| [Supertonic 3 Light5](cards/supertonic3-light5.md) | モデルリポジトリの`README.md`。用途・話者の調整内容・取得方法・実行条件・検証範囲・ライセンス |
| [Laya SM8750](cards/laya-sm8750.md) | モデルリポジトリの`README.md`。分類用途・SoC/QAIRT条件・取得方法・検証範囲・出所 |
| [Nemotron Bolt E4B](cards/nemotron-bolt-e4b.md) | LAMI向けの導入案内。既存配布元のGGUF＋mmprojを、コミットとハッシュを固定して案内 |

Light5とLayaはHugging Faceのメタデータ付きモデルカード形式です。Nemotronは重みを再配布するモデルリポジトリを作らないため、導入案内カードとして分けています。

## 推奨する配布構成

| 対象 | 配布方法 | 準備状況 |
| --- | --- | --- |
| 学習済みSupertonic 3 Light5 | `ninbyo02/lami-supertonic3-light5`にCPU一式 | 7ファイルのハッシュを固定、カード・ライセンスを用意 |
| LAMI Laya SM8750 | `ninbyo02/lami-laya-sm8750`にモデル・tokenizer | 3ファイルを固定。QAIRTランタイムは別途必要 |
| Nemotron 3.5 Bolt E4B GGUF＋mmproj | 既存配布元のコミットとハッシュを固定して案内 | Q4_0＋F16 mmproj、公式Q4_K_M＋BF16 mmprojを記録 |
| 日本語ASR | 既存ReazonSpeechモデルの入手・取り込みを案内 | アプリ採用済みの4ファイル |
| Light5 NPU追加データ | CPU一式と分けた対応端末用追加配布 | 2本のハッシュは既知。配布元の実ファイルは要回収 |

Nemotronの手元のQ4_0はbartowski配布版です。現時点で自作の調整済み重みとしてアップロードする理由は確認できていません。生成設定やプロンプトの調整は、重みの変更と区別してアプリ側の設定として記録します。将来、独自量子化や追加学習を採用した場合は、その変更と評価を添えて別リポジトリを追加します。

Light5、Laya、Nemotron本体、mmprojという選定は妥当ですが、利用者がマイクで会話するにはASRの導線も必要です。mmprojとLayaは全員に必須のダウンロードにはしません。

## ローカル候補の再生成

`scripts/huggingface_models.py prepare`はカタログに明記したファイルだけをコピーし、全ファイルのサイズとSHA-256を照合します。ソースディレクトリ全体をアップロード用にコピーしません。開発用の絶対パスを含む元manifestは、移植可能な出所情報へ置き換えます。

既存の配布候補は `release-manifest.json` に生成時のリポジトリIDを保持しています。`ninbyo02` 向けの候補は、未作成の出力先を指定して再生成してください。

```bash
python3 scripts/huggingface_models.py prepare supertonic3-light5 \
  --source supertonic=/home/sato/project/lami-supertonic-voice/clone/deployment/lami-supertonic3-v1/model \
  --source voice=/home/sato/project/lami-supertonic-voice/clone/reports/qwen-clear-high-20261124/selected-voice \
  --output artifacts/huggingface-release-ninbyo02/supertonic3-light5

python3 scripts/huggingface_models.py prepare laya-sm8750 \
  --source laya=artifacts/laya-qairt250-migration-54kae3jr/bundle \
  --source laya-tokenizer=/home/sato/project/laya-lami-train/tokenizer \
  --output artifacts/huggingface-release-ninbyo02/laya-sm8750
```

梱包を確認します。余分なファイル・symlink・欠損・改変も拒否します。

```bash
python3 scripts/huggingface_models.py verify supertonic3-light5 \
  artifacts/huggingface-release-ninbyo02/supertonic3-light5
python3 scripts/huggingface_models.py verify laya-sm8750 \
  artifacts/huggingface-release-ninbyo02/laya-sm8750
```

Light5の`manifest.json`は既存の配置スクリプトでも検証できる形式です。Layaの配布候補はモデルのみで、既存の実行用バンドルとは区別します。

## 認証後の非公開アップロード

準備・検証は標準ライブラリだけで実行できます。転送には`huggingface_hub`を使います。アクセストークンはチャットやリポジトリに貼らず、ローカルの`hf auth login`で設定します。本人確認だけでなく、`ninbyo02`配下に新規モデルリポジトリを作成して書き込める権限が必要です。初回の転送試行はリポジトリ作成時の403で停止しており、モデルのアップロードは行えていません。

```bash
python3 -m venv artifacts/huggingface-tools/.venv
artifacts/huggingface-tools/.venv/bin/pip install -r distribution/huggingface/requirements.txt
artifacts/huggingface-tools/.venv/bin/hf auth login

artifacts/huggingface-tools/.venv/bin/python scripts/huggingface_models.py upload \
  supertonic3-light5 artifacts/huggingface-release-ninbyo02/supertonic3-light5
artifacts/huggingface-tools/.venv/bin/python scripts/huggingface_models.py upload \
  laya-sm8750 artifacts/huggingface-release-ninbyo02/laya-sm8750
```

アップロード用コマンドは`ninbyo02`の認証を確認し、非公開リポジトリだけを作成・更新します。既存の公開リポジトリは変更しません。転送前に再検証し、固定したファイル一覧だけを送信します。返された`revision`を利用者向けダウンロードへ固定してください。

上記は非公開の候補アップロードです。公開設定への切り替えは含みません。

## 公開前に残る確認

- Light5は採用済み2026-11-24話者を固定。端末上で継続学習した個別voiceの抽出・同一性確認は行っていない。学習基準音声とQwen3-TTSモデルの出所・条件をカードへ十分に残す。
- Layaはモデルの元チェックポイントの正確なコミットを追跡する。カタログの`license_observed_revision`を学習元コミットと取り違えない。
- LayaのRelease版への実行サービス・JNI組み込みを実装・確認する。Debug版のモデル取り込みだけでは実行ランタイムは揃わない。NPU用QAIRTライブラリの配布条件はモデルのライセンスと別に確認する。
- Light5 NPUのコンテキスト2本を回収し、既知のSHA-256と照合して追加バンドルを用意する。
- 実際に配布するAPKと端末で、LLM＋mmprojの読み込み、TTS、ASR、同時利用時のメモリー・遅延を確認する。今回のPC上の梱包検証を実機性能の証拠にしない。

## ライセンスの出所

- [Supertonic 3 Open RAIL-M](https://huggingface.co/Supertone/supertonic-3/blob/3cadd1ee6394adea1bd021217a0e650ede09a323/LICENSE)
- [sherpa-onnx変換リポジトリのMIT](https://huggingface.co/csukuangfj2/sherpa-onnx-supertonic-3-tts-int8-2026-05-11/blob/cca5a0e6c96e1d2c720986bf7e75fcc81dee3ae4/LICENSE)
- [Laya MultilingualのApache-2.0表記](https://huggingface.co/convaiinnovations/laya-multilingual/blob/d271d5625fc09acfb6e28398584275fdbec9134f/README.md)と[Apacheのライセンス本文](https://www.apache.org/licenses/LICENSE-2.0.txt)
- [NVIDIA Nemotronのモデルカード・適用条件](https://huggingface.co/nvidia/NVIDIA-Nemotron-3.5-Bolt-E4B-4GB/blob/f42033d1f1cbbb6c01610ee05d33644e7a611f49/README.md)
- [Hugging Faceのアップロード手順](https://huggingface.co/docs/huggingface_hub/guides/upload)
