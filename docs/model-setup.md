# モデルのダウンロードとセットアップ

2026-12-10時点の準備状況です。`takaX15`へのLight5とLayaのアップロードは未実施です。GGUFの取り込みはアプリで利用でき、Light5とLayaの一般向け取り込みは追加実装が必要です。

## どのモデルが必要か

| 使いたい機能 | 必要なもの | ダウンロード容量の目安 |
| --- | --- | ---: |
| 端末内のテキスト会話 | Nemotron 3.5 Bolt **E4B** GGUF | Q4_0で5.22 GB |
| 画像や対応する音声入力 | 対応する同系統のmmprojを追加 | F16で0.99 GB追加 |
| ラミィの声で読み上げ | LAMI Supertonic 3 Light5一式 | 145.3 MB |
| マイクから日本語を文字起こし | ReazonSpeech K2 v2一式 | 展開後169.2 MB |
| Layaによる入力分類 | LAMI Laya SM8750＋対応ランタイム | モデル等529.5 MB＋ランタイム |
| Light5のSM8750 NPU加速 | CPU一式＋NPUコンテキスト＋対応アプリ | コンテキスト270.1 MB追加 |

容量はファイルの大きさで、実行中に必要なRAMとは異なります。ダウンロードキャッシュや取り込み中のコピーにも空き容量が必要です。Nemotron・TTS・ASRを同時に使えるメモリー量と速度は、端末で確認する必要があります。

通常の音声会話は、ASRで文字起こしした文章をLLMへ渡し、Light5で読み上げられます。この構成だけならmmprojは必須ではありません。Layaは対応端末向けの追加機能として案内します。

## Nemotron GGUFとmmproj

現存する手元のQ4_0は、次の既存配布ファイルと同じ識別情報です。独自に調整した重みとして再配布する根拠は確認できていません。

- [GGUFをダウンロード：Q4_0、5.22 GB](https://huggingface.co/bartowski/NVIDIA-Nemotron-3.5-Bolt-E4B-GGUF/resolve/7a243bc11b80212594a71d2ecddde5798a43e265/NVIDIA-Nemotron-3.5-Bolt-E4B-Q4_0.gguf)
- [mmprojをダウンロード：F16、0.99 GB](https://huggingface.co/bartowski/NVIDIA-Nemotron-3.5-Bolt-E4B-GGUF/resolve/7a243bc11b80212594a71d2ecddde5798a43e265/mmproj-NVIDIA-Nemotron-3.5-Bolt-E4B-f16.gguf)
- [配布元のモデルカード](https://huggingface.co/bartowski/NVIDIA-Nemotron-3.5-Bolt-E4B-GGUF/tree/7a243bc11b80212594a71d2ecddde5798a43e265)

アプリのローカルモデル取り込み画面で「GGUF と mmproj をまとめて登録」を選び、2ファイルを指定します。テキストだけで使う場合はGGUFのみを取り込めます。ファイル取り込みの成功後、テキスト生成と画像の説明をそれぞれ確認してください。この組み合わせでのLAMI実機検証は、今回の配布準備では行っていません。

PCで版とハッシュを固定して取得する場合は、リポジトリ直下で実行します。転送用の`huggingface_hub`が必要です。

```bash
python3 scripts/huggingface_models.py fetch-upstream nemotron-bolt-e4b-q4-0 \
  --output artifacts/model-downloads/nemotron-bolt-e4b
```

GGUFだけを取得する場合は`--text-only`を追加します。取得はHubのキャッシュを使うため、中断後も同じコマンドで再開できます。完成した出力先は上書きしません。

[NVIDIA公式Q4_K_M版](https://huggingface.co/nvidia/NVIDIA-Nemotron-3.5-Bolt-E4B-4GB/tree/f42033d1f1cbbb6c01610ee05d33644e7a611f49)もカタログに固定しました。ただし、この版はGGUFだけで6.18 GBあります。現在のLAMIのNPU選択はQ4_0を要求するため、Q4_K_MをNPU対応として案内しません。Q4_0というだけでNPUで動作する保証にもなりません。

## Light5

配布予定のリポジトリ名は`takaX15/lami-supertonic3-light5`です。4つのONNXと`tts.json`、`unicode_indexer.bin`、学習済み`voice.bin`、検証用`manifest.json`を一式で配置します。1つのONNXや話者ファイルだけでは合成できません。

アップロード後、確定したコミットSHAを使って取得・検証できます。

```bash
python3 scripts/huggingface_models.py download supertonic3-light5 \
  --revision FULL_40_CHARACTER_COMMIT_SHA \
  --output artifacts/model-downloads/supertonic3-light5
```

現状の開発版への配置は[音声モデルの配置手順](voice-audition.md)を参照してください。配置後、設定の音声試聴欄を更新し、「Supertonic 3 Light5」を試聴して「チャットの読み上げに適用」を選びます。

NPU版は別追加データが必要です。カタログには必要な2本のコンテキストのサイズ・ハッシュを記録しましたが、ホスト側の配布元ディレクトリは今回の調査では見つかっていません。CPU版を先に配布し、NPU版は対応データの回収後に追加する構成です。

## Layaと音声認識

Layaの配布予定名は`takaX15/lami-laya-sm8750`です。SM8750 HTP v79、QAIRT 2.50.40.260831に固定します。Light5 NPU版はQAIRT 2.44.0.260225なので、両者のランタイムを混ぜて扱わないでください。Layaの公開版への組み込みとアプリ内インストールは準備中です。[開発用バンドルの手順](laya-qairt250-migration.md)を参照してください。

日本語ASRには、既存のReazonSpeech K2 v2モデル取り込みを利用します。[sherpa-onnx配布アーカイブ](https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01.tar.bz2)を展開した、encoder・decoder・joiner・`tokens.txt`の4ファイルが対象です。アプリは採用済みのサイズとSHA-256で照合します。

## アプリ内セットアップとして追加する導線

1. 「会話モデル」「ラミィの声」「日本語音声認識」を個別に選択。画像入力とLayaは必要な場合に追加する。
2. 各モデルの容量、ライセンス、対応端末を表示し、取得先の確定コミットを使う。
3. ダウンロードを再開可能にし、サイズとSHA-256を照合してから配置する。検証失敗やキャンセル時は、利用中のモデルを維持する。
4. Light5の試聴、ASRの短い認識、LLMの短い会話を確認してから使用設定を保存する。実行できた項目だけ準備完了と表示する。

このページは現在の取り込み手順と実装対象の整理です。上記4段階が一括で完了するアプリ内セットアップ機能は、まだ実装されていません。
