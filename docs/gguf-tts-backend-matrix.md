# NX733JでのLLM・Light5構成比較

状態: **NX733J / SM8750で実機比較を完了。今回の条件では、会話の応答開始を重視する構成として「LLM NPU＋Light5 FP32 GPU」を推奨する。** 相互フォールバックの補助側では、実際の演算移譲を確認できなかった。

測定データは[比較JSON](../artifacts/gguf-backend-matrix/comparison.json)、[完了・端末状態の記録](../artifacts/gguf-backend-matrix/completion.json)。LLMは導入済みの `NVIDIA Nemotron 3.5 Bolt E4B`、GGUF内のアーキテクチャは `gemma4`。モデル本体のファイル名はSHA-256 `576045a…b6628.gguf`。

## LLM単体の測定結果

同じ質問・greedy生成・履歴リセットで各3回。初期化と短いウォームアップを除いた中央値。NPU側は42トークン、GPU/CPU側は41トークンで終了し、最後の文が少し異なる。完全に同じ出力文の比較ではない。

| LLM構成 | 診断で観測した処理先 | デコード tok/s | 最初のトークン ms | プロセスPSS MiB |
|---|---|---:|---:|---:|
| NPU優先 | HTP0、CPU | 15.71 | **89.5** | 3,032 |
| NPU優先＋GPU補助を指定 | HTP0、CPU | 15.73 | 88.3 | 3,049 |
| GPU4層 | OpenCL、CPU | **16.23** | 631.3 | 5,287 |
| GPU4層＋NPU補助を指定 | OpenCL、CPU | 14.80 | 633.7 | 5,286 |
| CPU | CPU単独を指定 | 11.01 | 1,339.8 | 8,049 |

GPU4層はデコードだけでは僅かに速いが、最初のトークンまで約0.54秒余計にかかる。この質問の生成完了もNPU約2.76秒、GPU4層約3.16秒で、会話の開始にはNPUが有利だった。PSSはこの単一プロセスの試験での採取値で、通常アプリと別プロセスのLLMを合算した値ではない。

同じプロセスで構成を順に開き直すため、ランタイムが保持するキャッシュなどもPSSに影響し得る。特にCPUのmmapではファイルページも計上される。PSSを各構成の純粋な必要RAMやピーク値とは扱わない。

## NPUからGPUへの演算フォールバック

**結果: 高速化を確認できなかった。** 補助なし15.71 tok/s、GPU補助指定15.73 tok/sで、約0.14%の差は今回の試行では優位性と扱わない。配置診断の生成は正常完了したが、実行グラフの分割先はHTP0とCPUで、GPUへの演算移譲は観測されなかった。

GenieX 0.10.0のSDKは `HTP0,GPUOpenCL` のようなデバイス列を受け取れるが、通常はllama.cppの複数デバイスへの層分割になる。列の順序だけを変えて「未対応演算の代替先」を比較したことにはしない。

専用のJNI測定ライブラリでは、アプリに同梱された同じllama.cppを呼び、デバイスを `[HTP0, GPUOpenCL]`、重みの分配を `tensor_split=[1,0]` にする。重みをNPU側に配置し、GPUも演算スケジューラーに参加させる。CPUは最後の代替先として残る。**GPUで実際に処理したかは診断ログの分割先で確認し、未確認ならGPUへのフォールバック成功とは扱わない。**

実行途中のエラーからモデル全体をGPUへ開き直す障害復旧は、今回の演算配置試験とは別。移行時の再ロードやプロンプト再処理も必要になるため、定常時の高速化と混同しない。

## GPUからNPUへの演算フォールバック

**結果: NPUへの演算移譲を確認できなかった。** 補助指定の有無ともに、診断の分割先はOpenCLとCPUだった。補助指定では14.80 tok/s、補助なしでは16.23 tok/s。試行順序・温度・動作状態を固定していないため、差の全てを補助指定の因果効果とは断定しない。少なくとも今回の設定を高速化策として採用する根拠は得られなかった。

デバイスを `[GPUOpenCL, HTP0]`、重みの分配を `[1,0]` とする。ただし、導入済みBoltは約4.8GiBあり、既存実装では全GPU配置によるプロセス終了を避けるため、GPUに置く層を4層に制限している。測定用コードもこの上限を維持する。残りの重みはCPU側に置かれるため、これは**GPU4層＋NPU補助＋CPU**の比較であり、「LLM全体をGPUだけで動かした結果」とは表示しない。

NPUで演算が実行されたことを同じ診断ログで確認する。初期化失敗・非対応・空の出力は比較表の速度に採用しない。

## Light5との同時実行

LLMの最初のトークン直後から、全条件で同じ固定文をLight5に合成させた。各3回。LLM NPUの音声3条件では、質問だけでなく生成された返答文も一致していた。以下の「PCM」はメモリに届く音声データで、スピーカーの発音開始ではない。LLMの返答文を読ませた結果でもない。

| LLM | Light5 | LLM tok/s | 合成要求→最初のPCM ms | LLM開始→最初のPCM ms |
|---|---|---:|---:|---:|
| NPU | **FP32 GPU** | 14.94 | **573** | **663** |
| NPU | FP32 CPU | 16.58 | 2,316 | 2,407 |
| NPU | NPU | 15.76 | 2,901 | 2,990 |
| GPU4層 | FP32 GPU | 11.78 | 468 | 1,794 |
| GPU4層 | FP32 CPU | 7.35 | 2,576 | 3,909 |
| GPU4層 | NPU | 11.67 | 278 | 1,601 |

LLM NPU＋Light5 GPUは、CPU音声の場合よりLLMデコードが約9.9%遅い一方、音声データの到着は大きく早かった。プロセスPSSは約4,248 MiBで、FP32 CPU音声の約3,514 MiBより約734 MiB多い。ここでも応答開始と生成速度・メモリの交換条件が残る。

Light5 NPUのdenoiserは、LLM準備前の同文ウォームアップでは260ms、LLM NPUと重なる3回では2,744 / 2,821 / 2,841msだった。LLMをGPU4層にした3回では約195ms。QNN呼び出し内の待ちを含む実測であり、NPUの演算器だけの時間ではない。NPU単独の合成が速くても、同じNPUでLLMと重ねた場合の音声開始には不利になることが分かった。

全条件で同じ長さの153,104 frames（24kHz）が得られ、クリッピングは0。主観的な音質評価はこの試験では行っていない。NPU版はFP32 CPU/GPUと加速範囲・計算精度が異なる。

GPU音声の最初の収集は6返答の完了マーカー後にホスト側が終了コード143で中断し、JUnit終了・後始末の完了をその記録だけでは証明できなかった。端末保存とホスト保存の6行は一致した。推奨するNPU＋GPU音声は別に3回やり直し、JUnit完了とログ設定の復元まで確認し、表にはその中央値を使った。GPU4層＋GPU音声の3行は、この初回収集の参考値。

## 通常のストリーミング会話での再確認

実物のGenieXサービスの常駐NPUとLight5 GPUを使い、固定の質問テキストから実時間AudioTrackまで2返答を再確認した。モデル準備は約9.36秒で、発話開始の測定から分けた。マイク認識とChatScreen全体のUI操作は含めない。

| 返答 | 質問確定→発話開始 | 合成文の送出→最初のPCM | 発話途中の音切れ |
|---|---:|---:|---:|
| 1 | 1,278ms | 589ms | 0回 |
| 2 | 1,737ms | 564ms | 0回 |

両返答とも再生完了・JUnit合格。新しい2件の確認であり、以前の10返答の中央値2,097msと同じ標本ではない。今回の短い質問2件だけで、長い履歴や全ての会話の遅延を保証しない。[会話の記録](../artifacts/gguf-backend-matrix/conversation-gpu-confirmed/report.json)。

実機測定後は通常利用に戻し、ログ設定を元の `log.tag=S`、`log.tag.LamiLiveTiming` 未設定に復元した。通常APK、モデル本体、選択設定はこの実験では変更していない。

## 測定方法と解釈の限界

第1段階では同じBolt GGUF、4096コンテキスト、4 CPUスレッド、同じプロンプト、greedy生成、履歴リセット、同じ最大出力トークン数で以下を比較する。初期ロードと短いウォームアップは生成時間から分ける。

| LLM要求 | 重みの配置 | 補助 |
|---|---|---|
| `npu` | NPUへ全層要求 | CPU |
| `npu-gpu` | NPUへ全層要求 | GPU、CPU |
| `gpu` | GPUへ4層 | CPU |
| `gpu-npu` | GPUへ4層 | NPU、CPU |
| `cpu` | CPU | なし |

最初に演算配置を記録する診断実行を行い、その後は診断ログを止めて各条件を複数回測る。温度、Androidの熱状態、メモリ、生成内容、終了理由、実際の出力トークン数を残す。温度や生成長の偏りが大きければ順序を入れ替えて再比較する。

第2段階は有望なLLM構成について、固定文をLight5のFP32 CPU・FP32 GPU・既存NPUで生成し、LLMと重なった際の生成速度と最初・最後のPCM到着を測る。必要に応じて既存INT8 CPUも別条件で加える。Light5 NPUは主にdenoiserの加速で、GPU版はdenoiserとvocoderを加速する。精度と加速範囲が異なるため、同じ精度のGPUカーネル比較とは呼ばない。ネイティブログから実際のGPU/NPU実行・CPU復帰も確認する。

この第2段階は生成したLLM文の読み上げではなく、**同じ音声文を最初のLLMトークン直後から合成する資源競合試験**。音声出力機器、マイク認識、ChatScreenのUIは含めない。Light5をNPUとGPUの間で相互に切り替える新しい配布機能も、この測定コードには実装していない。

有望な構成は通常のストリーミング会話でも再確認し、発話開始・再生完了・音切れを確認した。割り込みは[以前の最終版検証](supertonic-light5-gpu-complete.md)を参照し、主観的な音質判定は今回の追加試験には含めない。**tok/sだけで会話用の最速を決めない。** 現在の製品経路にはLLM NPU使用中にLight5をCPUへ回す方針もあるため、NPU同時使用の実験をそのまま通常動作とは扱わない。

今回の速度比較は一つのプロンプト、各3回、決まった順序で行った。電池温度はLLM単体29〜30℃、同時実行31〜33℃で、Androidの熱状態は全て0。温度や動作クロック・電力設定を完全に固定した試験でも、帯域を直接測った試験でもない。小差の統計的な優位性や、他機種・別モデル・GPU層数全般の最適値は主張しない。

初期確認のmmap配置でのSIGKILLと、簡易チャット整形関数がGGUFのJinjaテンプレートを処理できなかった試行は、速度比較から除いた。最終はSDKに合わせてCPUだけmmap、NPU/GPUは通常読み込みとし、該当する1ユーザー・テキスト入力の形式をGGUF内テンプレートのJinja出力と照合してから測った。

## 測定コード

- [JNIの配置・生成プローブ](../scripts/voice/gguf_backend_probe.cpp): 同梱llama.cppのC ABIを動的に呼ぶ。GenieXの製品サービスそのものの処理時間とは区別する。
- [ビルダー](../scripts/voice/prepare_gguf_backend_probe.py): ピン留めされたソースのSHA-256を確認してヘッダーを使う。製品のネイティブライブラリは変更しない。
- [実機試験](../app/src/androidTest/java/io/github/ninbyo02/lami/geniex/GenieXBackendMatrixInstrumentedTest.kt): 固定プロンプト、前面の確認、温度・メモリ・PCMの記録。
- [収集スクリプト](../scripts/voice/run_gguf_backend_matrix.py): 専用プローブを配置し、instrumentationとログを収集してログ設定を復元する。開始時にLAMIの既存推論プロセスを終了し、測定への混入を避ける。通常の履歴・モデル選択設定は変更しない。
- [集計スクリプト](../scripts/voice/analyze_gguf_backend_matrix.py): 配置診断、速度、固定文の同時実行、収集の完了状態をまとめる。

実機では、[最初にビルド成功した試験APK](../artifacts/gguf-backend-matrix/probe/test-prepared.apk)と、[測定用ライブラリ](../artifacts/gguf-backend-matrix/probe/liblami_backend_probe.so)を使った。測定対象の通常APKのSHA-256は `8c8b712096ac146ca8b1be113cf5a888a8811395ac37efcba14f769a7d55e4d8`。必要なランタイムABIは実機の同梱ライブラリと照合した。

全測定区間のネイティブログは、測定開始時と同じインストール先を参照していた。測定を終えて端末を通常利用へ返した後の読み取りでは、通常APKが別版 `c6e5b39e…62217c` へ更新されていた。当試験で通常APKの導入は行っておらず、この終了後の版を測定済みとは扱わない。[区間ごとの実行パス](../artifacts/gguf-backend-matrix/apk-paths-per-run.json)、[終了後の読み取り](../artifacts/gguf-backend-matrix/device-after.json)。

試験APKはV1で、現ソースに後から加えた実行時SHAチェック・追加のログマーカー・`supported`フィールドは含まない。実機のABI照合はホストから実施し、生成の成功は完了した行・正のトークン数・JUnit記録から判定した。V1の行に `supported` がないため、古い収集JSONの `supported_rows=0` は「生成成功0件」を意味しない。試験APK更新時のビルドは、別作業中のアプリ全体のコンパイル状態に影響を受けたため、既に成功していたV1を固定して使った。現ソースのV2を実機で検証済みとは扱わない。

```bash
python3 scripts/voice/prepare_gguf_backend_probe.py \
  --output artifacts/gguf-backend-matrix/probe

ANDROID_ADB_SERVER_PORT=5041 ADB_SERVER_PORT=5041 \
ADB_SERVER_SOCKET=tcp:127.0.0.1:5041 \
android build :app:assembleStandardDebugAndroidTest

# 実機の画面を確保してから、試験APKだけを導入する。
ANDROID_ADB_SERVER_PORT=5041 ADB_SERVER_PORT=5041 \
ADB_SERVER_SOCKET=tcp:127.0.0.1:5041 \
android install --device=DEVICE_SERIAL \
  --apks=app/build/outputs/apk/androidTest/standard/debug/app-standard-debug-androidTest.apk

python3 scripts/voice/run_gguf_backend_matrix.py \
  --serial DEVICE_SERIAL --placement --repeats 1 \
  --modes npu,npu-gpu,gpu,gpu-npu \
  --output NEW_PLACEMENT_RESULT_DIRECTORY

python3 scripts/voice/run_gguf_backend_matrix.py \
  --serial DEVICE_SERIAL --repeats 3 --tokens 48 \
  --output NEW_SPEED_RESULT_DIRECTORY

# 第1段階の結果に応じて対象を絞り、Light5の条件を変える。
python3 scripts/voice/run_gguf_backend_matrix.py \
  --serial DEVICE_SERIAL --modes npu,npu-gpu --tts gpu \
  --output NEW_CONCURRENT_RESULT_DIRECTORY
```

`--placement` は大量の配置診断ログを出すため、その生成時間を速度順位には採用しない。複数の収集コマンドは順番に実行し、端末で別の推論や実機試験を並行させない。
