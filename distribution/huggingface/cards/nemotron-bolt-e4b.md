# LAMI向け Nemotron 3.5 Bolt E4B 導入カード

LAMIの端末内会話で使うNemotron 3.5 Bolt **E4B**の取得・登録手順です。このカードは既存配布モデルの導入案内で、LAMI独自の追加学習済み重みを配布するカードではありません。

## 用途と構成

| 項目 | 内容 |
| --- | --- |
| モデル系統 | NVIDIA Nemotron 3.5 Bolt E4B |
| GGUF配布元 | bartowski/NVIDIA-Nemotron-3.5-Bolt-E4B-GGUF |
| LAMIでの用途 | 端末内のテキスト会話。対応するmmprojで画像等の入力を追加 |
| 案内するGGUF | Q4_0、約5.22 GB |
| 追加のmmproj | F16、約0.99 GB |
| 合計 | 約6.21 GB。実行時のRAM使用量とは異なる |
| 配布コミット | `7a243bc11b80212594a71d2ecddde5798a43e265` |
| 検証状況 | 手元のGGUFと上流SHA-256の一致を確認。LAMIでの本体＋mmproj実機検証は未実施 |

通常の日本語音声会話を、音声認識で文字起こししてLLMへ渡し、Light5で読み上げる構成では、mmprojは必須ではありません。

## ダウンロード

- [GGUF：NVIDIA-Nemotron-3.5-Bolt-E4B-Q4_0.gguf](https://huggingface.co/bartowski/NVIDIA-Nemotron-3.5-Bolt-E4B-GGUF/resolve/7a243bc11b80212594a71d2ecddde5798a43e265/NVIDIA-Nemotron-3.5-Bolt-E4B-Q4_0.gguf)
- [mmproj：mmproj-NVIDIA-Nemotron-3.5-Bolt-E4B-f16.gguf](https://huggingface.co/bartowski/NVIDIA-Nemotron-3.5-Bolt-E4B-GGUF/resolve/7a243bc11b80212594a71d2ecddde5798a43e265/mmproj-NVIDIA-Nemotron-3.5-Bolt-E4B-f16.gguf)
- [配布元のモデルカード・ファイル一覧](https://huggingface.co/bartowski/NVIDIA-Nemotron-3.5-Bolt-E4B-GGUF/tree/7a243bc11b80212594a71d2ecddde5798a43e265)

Hugging Face CLIでも、同じコミットから2ファイルだけを取得できます。

```bash
hf download bartowski/NVIDIA-Nemotron-3.5-Bolt-E4B-GGUF \
  NVIDIA-Nemotron-3.5-Bolt-E4B-Q4_0.gguf \
  mmproj-NVIDIA-Nemotron-3.5-Bolt-E4B-f16.gguf \
  --revision 7a243bc11b80212594a71d2ecddde5798a43e265 \
  --local-dir ./nemotron-bolt-e4b
```

## LAMIへの登録

1. LAMIの設定からローカルモデルの取り込み画面を開きます。
2. 「GGUF と mmproj をまとめて登録」で、上記2ファイルを指定します。テキスト会話だけならGGUFのみを取り込めます。
3. 短いテキスト会話が生成できることを確認します。画像も使う場合は、画像を添付して説明を求め、読み込みと実際の入力処理を確認します。

取り込みが成功した状態と、推論が成功した状態は区別してください。Q4_0は現在のLAMIでNPUを選択するための条件ですが、形式がQ4_0というだけで、このモデルのNPU実行を保証するものではありません。

## 照合用情報

| ファイル | 正確なバイト数 | SHA-256 |
| --- | ---: | --- |
| `NVIDIA-Nemotron-3.5-Bolt-E4B-Q4_0.gguf` | 5,223,863,648 | `576045a32183bd9945ecf4b7b007592da8eaa9f277beb7de566101571b1b6628` |
| `mmproj-NVIDIA-Nemotron-3.5-Bolt-E4B-f16.gguf` | 990,373,664 | `64c6e621ee6a791765ad251f808b3981da5a1722c52b0ed473f0e4156617e6e2` |

GGUFは手元のファイルでも全量ハッシュを照合しました。mmprojは上流の当該コミットに記録されたハッシュを固定しています。2ファイルを組み合わせたLAMI実機試験は別途必要です。

## 対応環境・ライセンス

大きなモデルとmmprojの同時読み込みには、保存容量に加えて実行用メモリーが必要です。ASR・TTSとの同時使用や長いコンテキストでの余裕は、対象端末で確認してください。

モデルの利用条件は、[元モデルのカード](https://huggingface.co/nvidia/NVIDIA-Nemotron-3.5-Bolt-E4B-BF16)と、上記の配布元にあるライセンス・通知に従ってください。LAMIのアプリライセンスをモデルの利用条件として適用するものではありません。
