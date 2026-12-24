# LAMIの実機なし開発環境

## 現行のStandardDebugで会話を検証する

Android 14以降のAVDを用意し、現在のリポジトリルートから実行する。

```sh
./scripts/emulator.sh chat-smoke
```

AVDとADB serialは `scripts/emulator.env` の設定を使う。指定して起動する場合は、`./scripts/emulator.sh list` でAVD名を確認する。

```sh
./scripts/emulator.sh chat-smoke LAMI_API_35 emulator-5560
```

コマンドは本体とテストAPKを組み立て、検証用アプリID `io.github.ninbyo02.lami.emulatorsmoke` のStandardDebugを指定したAVDにインストールする。通常のチャット画面から送信し、途中の固定応答を受け取ったところで停止し、同じ入力を再送する。停止と完了の保存を確認してからアプリのプロセスを停止し、新しいプロセスでチャット一覧から同じ会話を開く。全工程が成功すると `Chat smoke passed` を表示する。

APKの出力先は `build/emulator-chat-smoke/app`。固定応答はエミュレーター内のテスト用HTTPサーバーが返す。履歴確認後にテスト会話を削除し、AVDは起動したままにする。ビルドの依存がキャッシュ済みなら、末尾に `-- --offline` を指定できる。

## DSP待機と内蔵ADBの検証

Android 15の専用AVDで `-Plami.emulatorDspTest=true` を指定したStandardDebugを使う。検証用アプリIDは `io.github.ninbyo02.lami.dspemu`。実際のワイヤレスADB、TLSペア設定、shell UID 2000のサービス、Binder、音声アシスタントと日本語音声認識を通し、DSPのモデルロードと検出通知を模擬する。模擬DSPは通常のDebugでは無効で、Releaseには模擬実装を同梱しない。Qualcomm実機では音声検出精度と実際の消費電力も確認する。

```sh
./gradlew --build-cache -Plami.allowMissingQairt244Jni=true \
  -Plami.standardNpuRuntimeEnabled=false \
  -Plami.standardQairtNativeDir=build/no-qairt-dsp-emulator \
  -Plami.voiceAuditionSherpaAar=app/libs/sherpa-onnx-1.13.6.aar \
  -Plami.emulatorDspTest=true :app:assembleStandardDebug :app:assembleStandardDebugAndroidTest

git lami-device probe-install --serial emulator-5560 \
  --package io.github.ninbyo02.lami.dspemu \
  --apk app/build/outputs/apk/standard/debug/app-standard-debug.apk
git lami-device probe-install --serial emulator-5560 \
  --package io.github.ninbyo02.lami.dspemu.test \
  --apk app/build/outputs/apk/androidTest/standard/debug/app-standard-debug-androidTest.apk

adb -s emulator-5560 shell am instrument -w -r \
  -e class io.github.ninbyo02.lami.asr.platform.sva.SvaEmulatorStandbyTest \
  -e svaEmulatorAudit true \
  io.github.ninbyo02.lami.dspemu.test/androidx.test.runner.AndroidJUnitRunner
```

初回はAVDの開発者向けオプションでワイヤレスデバッグを許可し、「ペア設定コードによるペア設定」を表示する。テストの実行時に表示されたペア設定用のポートと6桁コードを `-e svaPairingPort <ポート> -e svaPairingCode <コード>` として追加する。以降は保存済みのLAMIのペア設定を使用する。

テストはワイヤレスデバッグの停止・再開、接続ポートの変更、shellプロセスの終了、画面消灯、音声アシスタントの一時的な選択変更を行うため、専用AVDを使う。Shizukuが未導入であることを確認した上で、自動接続、Binder切断後の再接続、無音候補の再待機、CPU待機への退避と静音時の復帰、WakeLockの解放を検証する。

## PC CPU推論とGoogle TTSを使う環境

PCデスクトップ／アプリ一覧の **LAMI Emulator Development** から起動できる。
Google日本語TTSを備えたAndroidエミュレータ、PC CPU推論、画面と音声の転送をまとめて準備する。
起動済みのエミュレータ・サーバー・転送画面を再利用する。

### 開く・状態確認
現在のPCの作業リポジトリは `/home/sato/lami-tts-daemon/emulator-tts-integration-20261017`。
このディレクトリから:

```sh
python3 scripts/voice/start_emulator_development.py start --install-shortcut
python3 scripts/voice/start_emulator_development.py status
```

- AVD: `LAMI_GoogleTTS_API36_1`、serial: `emulator-5582`、Android API36.1 x86_64。
- アプリ: `io.github.ninbyo02.lami.assistantprobe`（エミュレータ用debug版）。
- 推論: `127.0.0.1:11436`、汎用Gemma4 E2BをPC CPUで実行。Androidからは `10.0.2.2:11436`。
- 読み上げ: Google TTS、日本語パック導入済み、Voice I、話速0.92・ピッチ1.18。
- メディア音量: 現在12/15。必要ならエミュレータ側の音量を調整する。
- 画面／音声: scrcpy、PC音声はPulseAudio経路。

起動コマンドは通常チャットを開き直してCPU推論とAndroid TTSを有効にする。保存済み会話は消去しない。
画面を閉じてもエミュレータと共有CPUブリッジは稼働し続ける。もう一度起動すれば画面を開き直せる。
PC再起動後はログインしてから起動する。OSログイン時の自動起動は設定していない。

ログと直近の状態JSONは `~/.local/state/lami-emulator-development/`。
モデル・Python環境・SDK・scrcpyのパスは起動コマンドの引数で変更可能（`--help`）。
初期インストール済みAPK・AVD・音声データがない場合は、先に既存のビルド／Google TTS準備手順を実施する。
このコマンドはパッケージやモデルをインターネットから自動取得しない。

### 会話と読み上げの確認
```sh
python3 scripts/voice/check_emulator_android_tts.py --serial emulator-5582 --output /tmp/lami-tts-check.json
python3 scripts/voice/run_phone_free_development.py --serial emulator-5582 --output-dir /tmp/lami-development-check
```

最初は通常画面の日本語回答→Google TTSの再生完了を確認する。
次は日本語6ターンのCPU回答、通常画面の履歴・生成停止・停止後の復帰・Room保存・再起動を検証する。
両方とも新しい会話を追加し、対象debugアプリだけを再起動する。結果JSONは成功・失敗を明示する。
自動検証で確認するTTS完了と、スピーカーからの実際の可聴性・声質は区別する。

### 開発したAPKを反映する
リポジトリの変更後、エミュレータ向けのdebug APKをビルドする。

```sh
JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ANDROID_HOME=/home/sato/Android/Sdk ./gradlew :app:assembleStandardDebug -Plami.standardNpuRuntimeEnabled=false -Plami.allowMissingQairt244Jni=true -Plami.standardGpuOpenClEnabled=false --offline --no-daemon --max-workers=2
/home/sato/Android/Sdk/platform-tools/adb -s emulator-5582 install -r app/build/outputs/apk/standard/debug/app-standard-debug.apk
python3 scripts/voice/start_emulator_development.py start
```

`standardNpuRuntimeEnabled=true` のAPKは別パッケージになるため、この環境用には使わない。
`install -r` で会話・設定を保持して更新する。データ消去やAVD再作成は通常の開発手順に含めない。
実機NPUの動作・速度・消費電力・音声同時処理の保証には、別の実機検証が必要。

関連: `emulator_android_tts_ja.md`、`phone_free_development_ja.md`。

### 検証した起動動作
2026-10-17: 状態確認、連続2回の起動（同一プロセス再利用）、閉じた転送画面の再作成、AVD停止後の起動とTTS設定保持を確認した。
PC全体の再起動は実施していない。共有のCPUブリッジを停止せずに再利用しているため、ブリッジの未起動時の自動起動分岐は今回の実測対象外。
起動・状態確認は環境の準備状況を判定する。会話・モデル品質・可聴性を保証する判定ではない。

最終一括検証も合格: CPU日本語6ターン全問正答、通常画面の履歴・停止・復帰・Room保存・再起動が成功。Python 36テスト成功。結果は `docs/reviews/emulator-tts-integration-20261017/`。

`--install-shortcut` は現在のチェックアウトの絶対パスからデスクトップとアプリ一覧のランチャーを生成する。リポジトリを移動した場合は、その場所で再実行する。

統合時の停止試験は、固定時間待ちでは停止されないケースがあったため、新しい要求ID・入力SHA256・実行中状態を確認してから停止を押す方式にした。CANCELLED保存と復帰の合格条件は変更していない。最初の失敗結果もレビュー用ディレクトリに保存した。
