---
license: apache-2.0
pipeline_tag: text-classification
language:
- ja
tags:
- laya
- lami
- qnn
- qualcomm
- sm8750
- on-device
base_model: convaiinnovations/laya-multilingual
---

# LAMI Laya SM8750

LAMIの入力分類に用いる、Laya派生モデルのSM8750 HTP v79用コンテキストです。生成LLMではなく、アプリ内の固定プロンプト・トークナイザー・分類ラベルと組み合わせる判定モデルです。約529.5 MBのモデル・メタデータ・トークナイザーを配布する構成です。

## このモデルでできること

ユーザーの入力を、端末内のLLM・サーバー側LLM・端末操作・外部ツール・追加確認の5種類に分類するためのモデルです。LAMIでは、対応する家電操作の依頼を分類する経路でも使用します。家電の登録・権限確認・実際の送信はアプリ側が担当します。

| 項目 | 内容 |
| --- | --- |
| 配布者 | ninbyo02 / LAMI |
| 用途 | LAMIの固定プロンプトに対する入力分類 |
| 対応ターゲット | Qualcomm SM8750 / HTP v79 |
| QAIRT | 2.50.40.260831 |
| 入力 | 固定256トークン、マーカー5個 |
| 配布形式 | コンパイル済みコンテキスト＋tokenizer＋メタデータ |
| 配布状態 | 公開前の候補。LAMIのDebug統合向け |

## 内容と動作条件

- `router.bin`: 有限値のattention maskへ修正し、QAIRT **2.50.40.260831**で量子化・コンパイルしたコンテキスト。
- `context-info.json`: ターゲットと入出力のコンテキスト情報。
- `tokenizer.json`: LAMIのネイティブトークナイザーが読むデータ。
- 固定256トークン、マーカー5個。アプリ内の`LayaRouteV2Prefix` / `LayaAppliancePrefix`と整合する必要があります。
- `runtime-requirements.json`: 必要なQAIRTランタイムの版・サイズ・ハッシュ。

上記QAIRT版はLight5 NPU版の2.44とは異なります。LAMIはLayaのランタイムを別サービスプロセスで使用します。単に最新版へ差し替えて使う形式ではありません。

## 利用と検証状況

この配布候補はLAMIのDebug統合向けです。CPU/GPUで直接開く汎用形式ではなく、他のSoCでの利用も確認していません。

アップロード後は、配布時に案内する40文字のコミットSHAを`REVISION`に指定して取得します。非公開の候補には配布先へのアクセス権も必要です。

```bash
hf download ninbyo02/lami-laya-sm8750 \
  --revision REVISION --local-dir ./lami-laya-sm8750

cd lami-laya-sm8750
sha256sum --check SHA256SUMS
```

必要なランタイムを正規のQAIRT SDKから用意し、LAMIの`scripts/stage_laya_qairt250_bundle.py`に`router.bin`を渡して実行用バンドルを組み立てます。トークナイザーとモデルの配置先はそれぞれ`files/laya/tokenizer.json`、`files/laya/qairt-2.50.40.260831/`です。

Debug版の**設定 → 音声・補助モデルの取り込み**では、この配布フォルダまたはZIPからモデル3ファイルを保存できます。既存のLayaデータは上書きせず、QAIRTランタイムの導入・試験設定の有効化は行いません。Release版にはこの候補を表示しません。一般利用者向けの実行ランタイムを含むセットアップは準備中です。

配布準備では、既存のコンテキストとトークナイザーのサイズ・SHA-256を照合し、コンテキストのターゲットと入出力形式を検証しました。新しい端末試験は行っていません。過去のQAIRT 2.47版の成績を2.50版の実機結果として扱うことはできません。

## 利用上の限界

固定プロンプトや分類ラベルを変更する場合は、モデルとの整合を再確認する必要があります。分類の成功は、家電が命令を受信したことや、操作が完了したことの証拠にはなりません。

一般向けの互換性・分類精度・端末上の遅延は、配布するAPKと同じ構成で追加確認が必要です。

## 出所とライセンス

元のモデル系統は[Convai InnovationsのLaya Multilingual](https://huggingface.co/convaiinnovations/laya-multilingual)で、Apache-2.0です。同梱`LICENSE`と`NOTICE`を確認してください。

この候補はLAMI向けの分類・マスク修正・QNN変換を含みます。学習元チェックポイントの正確なコミットは出所記録の追加確認が必要で、`release-manifest.json`でも未確定と明示しています。現行の上流コミットを学習元だと推定して記載していません。

QAIRTライブラリの配布権はモデルのApache-2.0とは別です。この候補はモデルとトークナイザーの配布範囲であり、QAIRTライブラリの再配布を許諾するものではありません。
