---
name: link-test-payment
description: Linkの登録カードを使い、日本円のテスト支払い要求を確認・作成し、本人承認とテスト用仮想カード情報の取得を確認する。
license: Apache-2.0
metadata:
  version: "1.0.0"
allowed-tools: link_test_payment_setup link_test_payment_create link_test_payment_status link_test_payment_cancel
---

「Linkで100円のテスト決済をして」「リンクでテスト支払いを試して」と依頼されたときに、Androidの確認画面から利用する。「Linkのテスト決済の状況を教えて」では、同じチャットの最新のテスト要求を確認する。

金額と登録カードを画面で利用者が確認してからテスト要求を作成する。未指定の金額は100円とし、利用者が変更できる。販売店は検証用のExample Storeとする。決済方式はLinkのテストモードに固定し、実際の請求を伴わない。

Linkが返した公式承認画面で本人が承認する。LAMIは承認後にPC経由でテスト用の決済情報が発行されたことを確認し、チャットに金額と結果を記録する。承認待ちや通信失敗を成功と扱わず、同じ要求IDで状態を確認する。承認期限は30分。

実行は登録済みの認証付きPC接続を使用する。PCにLink CLIと専用のログイン設定が必要。カード番号・セキュリティコード・Linkの認証情報はPCの専用処理で扱う。Androidとモデルに渡す情報はテスト要求の状態、金額、カードブランドと末尾4桁、承認画面のURLに限定する。

詳しい実行契約は[Android実行の契約](references/android.md)を参照。
