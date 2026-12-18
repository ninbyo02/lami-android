# モデルのダウンロードとセットアップ

2026-12-18更新。GGUFに加え、Light5の基本セットとGPU・NPU用追加データを、通常の設定画面から取り込めます。Layaのモデル取り込みはDebug版だけに表示します。この案内ではLight5とLayaのHugging Face公開リビジョンをまだ固定していません。Light5・Layaは取得済みの配布フォルダまたはZIPを選ぶ方式です。 [Hugging Faceのプロフィール](https://huggingface.co/ninbyo02)

## モデルセンター（開発プレビュー）

**設定 → モデルセンター**では、公開リビジョンを固定した Nemotron Bolt E4B Q4_0 / Q4_K_M を選択し、利用条件と容量を確認してからダウンロード・登録できます。サーバー利用者にはダウンロードを要求しません。

- mmproj は選んだ LLM に固定された任意の依存ファイルです。別モデルとの混在はできません。
- 従量制でない通信のみが既定です。解除する場合は通信量に注意してください。HTTPS と固定 SHA-256・サイズを確認します。
- 一時停止や設定画面を閉じた場合、アプリ専用のバックアップ対象外 staging に途中データを保存します。同じモデルを指定して再開できます。「途中ファイルを削除」で未登録のデータだけを消せます。
- 検証完了後、既存の GenieX 登録先のコンテンツアドレス付き GGUF と対応 mmproj に登録します。既存選択を変更せず、既存の異なるデータを上書きしません。利用するには「GenieXモデル」の選択を行います。
- モデル実行可否・RAM・GPU/NPUを保証するものではありません。一般配布APKでは NPU が無効の場合があります。
- Light5・Laya は公開版のリビジョン確定待ちです。ASR は同梱の ReazonSpeech 4ファイルを検証して通信不要で導入でき、従来のファイル取り込みも維持します。ネイティブ実行コードは自動取得しません。
- ASR/TTS/Router/Embedding/VLA/独立 Vision は論理上の役割です。mmproj は Vision の独立モデルではありません。現在の自動取得対象は LLM のみです。初回ウィザード、設定画面外で継続する UIDT、未導入モデルの自動更新は今後の段階です。

## どのモデルが必要か

| 使いたい機能 | 必要なもの | ダウンロード容量の目安 |
| --- | --- | ---: |
| 端末内のテキスト会話 | Nemotron 3.5 Bolt **E4B** GGUF | Q4_0で5.22 GB |
| 画像や対応する音声入力 | 対応する同系統のmmprojを追加 | F16で0.99 GB追加 |
| ラミィの声で読み上げ | LAMI Supertonic 3 Light5一式 | 145.3 MB |
| マイクから日本語を文字起こし | ReazonSpeech K2 v2一式 | 展開後169.2 MB |
| Layaによる入力分類 | LAMI Laya SM8750＋対応ランタイム | モデル等529.5 MB＋ランタイム |
| Light5のSM8750 NPU加速 | CPU一式＋NPUコンテキスト＋対応アプリ | コンテキスト270.1 MB追加 |
| Light5のNX733J / SM8750 GPU加速 | CPU一式＋GPU追加データ＋GPU対応アプリ | 約724.5 MB追加 |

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

配布予定のリポジトリ名は`ninbyo02/lami-supertonic3-light5`です。4つのONNXと`tts.json`、`unicode_indexer.bin`、学習済み`voice.bin`、検証用`manifest.json`を一式で配置します。1つのONNXや話者ファイルだけでは合成できません。

アップロード後、確定したコミットSHAを使って取得・検証できます。

```bash
python3 scripts/huggingface_models.py download supertonic3-light5 \
  --revision FULL_40_CHARACTER_COMMIT_SHA \
  --output artifacts/model-downloads/supertonic3-light5
```

### 設定画面から取り込む

1. 配布フォルダまたはZIPを端末から選べる場所に保存します。
2. **設定 → 音声・補助モデルの取り込み**で**Light5（CPU）**の基本セットを選びます。
3. **フォルダを選ぶ**または**ZIPを選ぶ**から配布データを指定します。コピーと検証の進捗が表示され、途中で中止できます。
4. 完了後、下の**音声モデル試聴**でLight5を選んで試聴し、**チャットの読み上げに適用**を押します。取り込んだだけでは、現在の音声選択は切り替わりません。

必要なファイルをアプリ内で固定したサイズとSHA-256に照合し、検証が完了してからアプリ専用領域へ配置します。同じデータがすでにあれば再利用し、既存のデータが異なる場合は上書きせず理由を表示します。従来の配置先にある学習済みの`voice.bin`も保護対象です。競合が出た場合、既存データを消して試す前に、使用中の声と配布版の違いを確認してください。

「取り込み済み」はモデルデータの保存状態です。対応する実行ライブラリ・端末・基本セットが揃っていない場合は、利用できない理由を別に表示します。保存完了だけでは合成の成功や性能を保証しないため、試聴で確認してください。開発用の配置スクリプトは[音声モデルの配置手順](voice-audition.md)に残しています。

### GPU・NPU用追加データ

Light5の基本セットを取り込んだ後、同じ画面でGPUまたはNPUの追加データを選びます。追加データだけでは音声合成できません。

| 追加データ | 実行条件 | 含むファイル |
| --- | --- | --- |
| GPU | NX733J / SM8750、GPU対応Supertonicランタイムを含むAPK | TFLite 2本、FP32 ONNX 2本、固定したLiteRTライブラリ2本、manifest |
| NPU | SM8750、QAIRT 2.44.0.260225とSupertonic NPU対応ランタイムを含むAPK | `ve-edge-t32-l64.bin`、`ve-edge-t64-l128.bin`、manifest |

GPUの追加データは既存の[Light5 GPUバンドル](supertonic-light5-gpu-app.md)の構成です。ランタイムのファイル名だけを合わせた別の`.so`は受け付けません。GPU・NPUの対応データを保存できても、実行条件を満たさない端末やAPKでそのアクセラレータが有効になるわけではありません。

フォルダ／ZIPは必要なモデルファイルを直下に置いたもの、またはそれらを1つのフォルダで包んだものを選びます。GPUの`runtime/`や配布物の`licenses/`はそのまま残します。アプリは採用した版のファイルだけを受け付け、欠損・重複・余分な実行ファイル・サイズや内容の不一致を検出したら取り込みを中止します。対応版のmanifestは検証済みファイルからアプリが生成します。

NPU版は別追加データが必要です。カタログには必要な2本のコンテキストのサイズ・ハッシュを記録しましたが、ホスト側の配布元ディレクトリは今回の調査では見つかっていません。CPU版を先に配布し、NPU版は対応データの回収後に追加する構成です。

## Layaと音声認識

Layaの配布予定名は`ninbyo02/lami-laya-sm8750`です。SM8750 HTP v79、QAIRT 2.50.40.260831に固定します。Light5 NPU版はQAIRT 2.44.0.260225なので、両者のランタイムを混ぜて扱わないでください。

Debug版では、同じ取り込み画面からモデル・context-info・tokenizerの3ファイルを保存できます。QAIRTランタイムの導入やLayaの試験設定の有効化は行いません。既存のLayaディレクトリが異なる内容なら、モデル以外のランタイムや設定も含めて上書きせず競合を表示します。Release版にはLayaサービス・JNIの組み込みが揃っていないため、この取り込み候補を表示しません。[開発用バンドルの手順](laya-qairt250-migration.md)を参照してください。

日本語ASRには、既存のReazonSpeech K2 v2モデル取り込みを利用します。[sherpa-onnx配布アーカイブ](https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01.tar.bz2)を展開した、encoder・decoder・joiner・`tokens.txt`の4ファイルが対象です。アプリは採用済みのサイズとSHA-256で照合します。

## 今後のセットアップ導線

1. 「会話モデル」「ラミィの声」「日本語音声認識」を個別に選択。画像入力とLayaは必要な場合に追加する。
2. 各モデルの容量、ライセンス、対応端末を表示し、取得先の確定コミットを使う。
3. ダウンロードを再開可能にし、サイズとSHA-256を照合してから配置する。検証失敗やキャンセル時は、利用中のモデルを維持する。
4. Light5の試聴、ASRの短い認識、LLMの短い会話を確認してから使用設定を保存する。実行できた項目だけ準備完了と表示する。

ファイル選択・コピー・照合・試聴への案内は実装済みです。Nemotron向けにはモデルセンターによる個別取得を実装しました。上記4段階が一括で完了する自動ダウンロード付きセットアップ機能は今後の段階です。
