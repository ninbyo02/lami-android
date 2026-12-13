# Light5の常駐会話・割り込み検証

2026-12-12追記：GPUとFP32 CPU代替の音声供給を修正し、最終版はそれぞれ10返答＋割り込み2回を途中の供給不足0回で完了した。[修正と最終の検証記録](supertonic-light5-gpu-complete.md)を参照。以下は2026-12-10の比較結果。

2026-12-10、NX733J / SM8750。修正版を端末へ更新し、**現行INT8 CPUとFP32 GPUは、それぞれ10回の返答と2回の割り込みを完了した。** 質問確定から発音開始までの中央値はCPU 3,124 ms、GPU 2,049 ms。今回の会話条件では34.4%短縮した。

中断後にLLMモデルを破棄していた処理を修正し、両経路とも常駐準備後の再ロードは0回だった。別途、NPUの生成を中断・resetした後の出力を固定seedで新規ロードと比較し、3件とも完全一致した。

GPUの発音開始は改善した。ただし、メモリ増加、LLMデコードの低下、短い相槌の後の供給不足が残るため、NX733J向けの選択可能な実験版を継続する。補助のFP32 CPU対照は未完走で、最終の比較表には含めない。

## 計測範囲と条件

質問の文字起こしが確定してから、LLMの返答生成、短句の送出、Light5、AudioTrackの発音位置までを測った。マイク認識時間とChatScreen全体のUI操作は含めない。LLM・Light5・PCMプレーヤーは実物を使い、履歴を次の質問へ引き継ぐ。前面の検証用Activityで条件をそろえた。一般の音声設定と会話履歴は変更していない。

LLMは端末に導入済みのNemotron-3.5-Bolt-E4B Q4_0をGenieX NPUで実行した。Light5は6 CPUスレッド、抑揚に応じた5〜7段階。現行CPUは定型句キャッシュを有効にした。GPUは事前準備して常駐させた。両条件とも同じ質問群で会話し、各回の返答内容は実際のLLMに生成させているため完全に同じ文章とは限らない。

音声出力は無音のAudioTrackで実時間再生し、PCMを保存した。検証音声は通常の音声改善データへ登録していない。先行する内蔵スピーカー試験は[GPU統合の記録](supertonic-light5-gpu-app.md)を参照。今回の連続測定は声質の主観評価ではない。

## 常駐後の結果

各10返答の中央値。メモリは割り込みを含む再生後のPSSで、ピーク値ではない。

| 指標 | 現行INT8 CPU | FP32 GPU |
|---|---:|---:|
| 質問確定→発音開始 | 3,124 ms | **2,049 ms** |
| 文を受け取ってから最初のPCM | 1,959.5 ms | **558 ms** |
| LLMの最初のトークン | 627.5 ms | 595.5 ms |
| LLMデコード | **15.59 tokens/s** | 13.90 tokens/s |
| アプリPSS | 466,155 KiB | 1,446,855 KiB |
| アプリ＋LLMプロセスPSS | 3,464,413 KiB | 4,451,543 KiB |
| 準備後のLLM再ロード | 0回 | 0回 |
| Android Thermal Status | 0 | 0 |
| バッテリー温度 | 35°C | 33〜34°C |

GPU条件ではアプリ＋LLMのPSSが約964 MiB増え、LLMデコードは現行CPU比10.8%低下した。モデルの精度、PCMの出し方、先頭余白の処理も異なるので、表全体をGPUカーネル単体の効果とは扱わない。2条件とも初回のLLM/TTS準備は計測範囲から分離した（今回の準備時間はCPU 12.6秒、GPU 9.5秒。CPU側は定型句キャッシュも作る）。

定型句キャッシュが効いた最初の「こんにちは。」は、CPUのPCMが44 msで届いたが、次の句を待つ予約時間があり、発音開始は1,824 msだった。GPUの同じターンは1,229 ms。PCMの到着だけでは体感を評価できない。

GPUのdenoiserはウォームアップを含め28回、全演算の非CPU実行を記録した。測定した会話のネイティブ呼び出しは27回すべてGPU要求で、CPU復帰は0回だった。duration predictor、text encoder、日本語前処理、リサンプルは既存のCPU処理を維持する。

[比較JSON](../artifacts/supertonic-light5-resident-20261210/optimized-comparison.json)、[現行CPUの全記録](../artifacts/supertonic-light5-resident-20261210/current-cpu-optimized/report.json)、[GPUの全記録](../artifacts/supertonic-light5-resident-20261210/gpu-optimized/report.json)。

## 割り込みとモデル再利用

変更前はLLM生成中の割り込みでモデルが閉じられ、次の要求で7,692 msの再ロードが発生した。修正後は、生成停止とJNI producerの終了を待ってテキストモデルを保持し、次の要求前にcontextをresetする。停止失敗や推論エラー、メディア入力は従来どおり破棄する。チャットのleaseを閉じた場合やidle timeoutでも解放する。

| 停止の計測 | 現行CPU | GPU |
|---|---:|---:|
| 生成中の割り込み→音声出力の解放 | 99 ms | 175 ms |
| 同上→進行中の推論を含む後始末 | 2,337 ms | 302 ms |
| LLM完了後の割り込み→音声出力の解放 | 120 ms | 289 ms |
| 同上→後始末完了 | 2,136 ms | 438 ms |
| 生成中断後の次の返答の発音開始 | 3,296 ms | 2,063 ms |

音が止まる時刻と、進行中のCPU推論が終了する時刻は別である。最初の試験で両者をまとめて2秒以内と判定した失敗は `current-cpu-r1/` に残した。

NPU SDKについては、中断・reset後の3つの固定seed出力が、新しく開いたcontextの出力と完全一致した。停止時間は61 / 70 / 66 ms。常駐会話でも中断後のモデル保持と再利用をログで確認した。[reset照合](../artifacts/supertonic-light5-resident-20261210/cancel-reset-optimized/report.json)。

## FP32の先頭余白と音声品質

FP32ストリームで200 ms以上の明確な先頭の静けさだけを短くした。発音直前80 msを残し、短い区切りや最初から信号がある弱い出だしは保持する。1秒判定できなければ元のPCMを流す。重み・精度・発音中のサンプルは変更しない。この処理はFP32 CPU対照にも適用される。

GPU試験では各句の先頭余白を合計6,560 ms短縮した。関連単体テスト63件が合格し、先頭の静けさが複数チャンクにまたがる場合、弱い出だし、短い区切り、判定できない無音の保持を確認した。

保存したCPU/GPU各10返答をローカルのfaster-whisper-smallで確認した。PCMは全件有限値、クリッピング0。先頭の「こんにちは。」「はい。」も認識された。一方、文中の「吐き出す」はGPUで「湧き出す」、現行CPUでも「焼き出す」と認識された。読みや声質の問題が解消したとは評価していない。[GPUのASR記録](../artifacts/supertonic-light5-resident-20261210/gpu-optimized-asr.json)、[現行CPUのASR記録](../artifacts/supertonic-light5-resident-20261210/current-cpu-optimized-asr.json)。

## 残る課題と比較の制限

- GPUの「はい。」の後で、全122,487 framesのうち20,870 framesを再生した時点にunderrunが1回あった。記録上、次のPCM到着はその約8 ms後だった。末尾の計数ではなく、短い相槌と次の文の継ぎ目の供給不足として扱う。現行CPUにも途中の供給不足が2回あった。短い先頭句だけ再生前の余裕を少し持つ方法を、次の検証対象にする。
- GPUアプリ約1.4GBとLLM約3GBが常駐する。CPU復帰用のFP32 ONNXとGPU用モデルの重複があり、CPU側の遅延ロードは設計・メモリ内訳の確認まで。復帰時間と失敗時動作も変わるため今回は実装していない。
- 補助のFP32 CPU対照は通常返答3ターンを記録した後、発音開始時点でLLMが既に完了しており、「生成中の割り込み」の条件を満たさず終了した。生成を長くするよう試験を調整した再実行も前面条件が維持されず終了した。両方とも未完走で、最終比較値には採用していない（`fp32-cpu-optimized/`、`fp32-cpu-control/`）。
- 一台で各条件一回ずつ、質問群は同じだが実際の返答は完全には一致しない。長時間・温度別の確定値や、他端末への一般化を示すものではない。

## 再実行と保存物

GPU用ランタイムを指定してAPKとAndroidTest APKをビルドし、両方を端末へ更新する。

```bash
android build :app:assembleStandardDebug -- :app:assembleStandardDebugAndroidTest \
  -Plami.voiceAuditionSherpaAar=artifacts/supertonic-light5-gpu-app-20261210/sherpa-gpu5-v3.aar

python3 scripts/voice/run_light5_resident_conversation.py \
  --adb /home/sato/Android/Sdk/platform-tools/adb --server-port 5041 \
  --serial DEVICE_SERIAL --mode gpu --output NEW_RESULT_DIRECTORY
```

`--mode current-cpu` は現行CPU、`--mode fp32-cpu` はFP32 ONNXのCPU対照。`--turns 1 --no-interruptions` で計測経路のみ確認できる。出力先は新しいディレクトリを使う。

解析は `scripts/voice/analyze_light5_resident_conversation.py RESULT_DIRECTORY ... --output comparison.json`。ログ設定は実行前に記録し、終了時に元へ戻す。対象アプリのUIDだけを回収し、既存ログは消去しない。

[導入済みアプリと最初のテストAPKのハッシュ](../artifacts/supertonic-light5-resident-20261210/optimized-apks/receipt.json)。途中でテストだけの生成中断プロンプトを6文から20文へ変更した。[変更内容と再実行のAPKハッシュ](../artifacts/supertonic-light5-resident-20261210/test-protocol-v2.json)。通常の質問群と製品コードはこの変更で変えていない。

## 変更箇所

- [常駐モデルの中断時処理](../app/src/main/java/io/github/ninbyo02/lami/geniex/GenieXService.kt)
- [先頭PCMの処理](../app/src/main/java/io/github/ninbyo02/lami/tts/LamiSupertonicLeadingPcm.kt)と[単体テスト](../app/src/test/java/io/github/ninbyo02/lami/tts/LamiSupertonicLeadingPcmTest.kt)
- [常駐会話の実機試験](../app/src/androidTest/java/io/github/ninbyo02/lami/tts/LamiLight5ResidentConversationInstrumentedTest.kt)
- [中断後のresetとfresh contextを比較する実機試験](../app/src/androidTest/java/io/github/ninbyo02/lami/geniex/GenieXCancelResetInstrumentedTest.kt)
