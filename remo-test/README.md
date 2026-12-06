# Nature Remo 赤外線テスト（Android）

初代 Nature Remo（Remo-01）などの Local API 対応機種で、赤外線の受信データ取得・端末内保存・再送信を試す独立した Android アプリです。Android 8.0（API 26）以降で動きます。パッケージ名は `io.github.ninbyo02.remotest`、ホーム画面の名前は「Remo テスト」です。

## ビルド・インストール

このリポジトリのルートで、既存プロジェクトと同じ JDK 21 / Android SDK を使います。

```bash
./gradlew :infrared:testDebugUnitTest :remo-test:assembleDebug :remo-test:lintDebug
adb install -r remo-test/build/outputs/apk/debug/remo-test-debug.apk
adb shell am start -n io.github.ninbyo02.remotest/.RemoTestActivity
```

テスト用 APK は `remo-test/build/outputs/apk/debug/remo-test-debug.apk` です。LAMI とは別のアプリとしてインストールされ、LAMI のモデルやアカウント設定は不要です。

0.1.5 では「家電リモコン（スマホから直接送信）」から機器別の登録・直接送信画面も開けます。共通実装は [infrared](../infrared/README.md) にあります。従来のテスト画面の「送信」は Remo からの送信、家電リモコン画面の各ボタンはスマホからの送信です。

## Android 実機での回帰テスト

JVM の単体テストに加え、Android 本来の JSON / 文字列処理で受信できることを確認します。次のテストは端末内の模擬 HTTP サーバーを使い、実物の Remo や保存済みの信号には触れません。

```bash
./gradlew :remo-test:assembleDebug :remo-test:assembleDebugAndroidTest
adb install -r remo-test/build/outputs/apk/debug/remo-test-debug.apk
adb install -r remo-test/build/outputs/apk/androidTest/debug/remo-test-debug-androidTest.apk
adb shell am instrument -w -r \
  -e class io.github.ninbyo02.remotest.RemoLocalClientInstrumentedTest \
  io.github.ninbyo02.remotest.test/androidx.test.runner.AndroidJUnitRunner
```

0.1.1 では、Android の正規表現エンジンで正常な受信データもエラーになる問題を修正しました。

0.1.2 では、JSON の読み取り失敗と必要な項目の欠落を区別して表示します。「不正です」という表現をやめ、何を読み取れなかったかを案内します。アプリ上部にはバージョン番号も表示します。

実物の Remo で、画面からの取得・保存・画面再作成後の保存名表示まで確認する場合は、元のリモコンを押した後に次を実行します。IP アドレスは実際の Remo に置き換えてください。同名・同一信号が既にあれば重複保存せず、送信ボタンは押しません。`remoHost` を指定しない通常のテストでは、この実機ワークフローはスキップされます。

```bash
adb shell am instrument -w -r \
  -e class io.github.ninbyo02.remotest.RemoLearningWorkflowInstrumentedTest \
  -e remoHost 192.168.1.50:80 \
  io.github.ninbyo02.remotest.test/androidx.test.runner.AndroidJUnitRunner
```

## 実機での使い方

1. Nature Home 公式アプリで Remo の初期設定と Wi-Fi 接続を済ませ、USB 電源を接続しておきます。
2. Android スマホを Remo と同じ LAN に接続します。ゲスト Wi-Fi などの端末間通信を禁止するネットワークは使えません。
3. ルーターの接続端末一覧などから Remo の IP アドレスを調べます。
4. 「Remo テスト」を開き、IP アドレスを入力します。`192.168.1.50`、`http://192.168.1.50`、`Remo-XXXXXX.local`、`192.168.1.50:80` の形式を受け付けます。`.local` の名前解決ができない端末では IP アドレスを使ってください。
5. 元のリモコンを Remo に向けてボタンを短く押し、続けて「受信データを取得」を押します。
6. 周波数・時間区間数・JSON を確認し、保存名を入力して「名前を付けて保存」を押します。
7. 「この信号を送信」か、保存した信号の「送信」を押し、家電の反応を確認します。送信ボタンを押すと実際に赤外線を送ります。

信号と接続先はアプリ内に保存され、再起動後も使えます。「JSONをコピー」で受信信号を他のアプリに貼り付けることもできます。アンインストールやアプリのデータ消去では保存内容が消えます。

0.1.3 では「短押しで送信（音量ボタン向け）」を初期状態でオンにしています。Sony SIRC 方式と判断でき、同じコマンドが長く繰り返されている信号だけを、送信時に短押し相当の3フレーム・約135msへ短縮します。保存する波形やJSONのコピーは元のデータのままです。チェックを外すと学習した長さで送信します。認識できない形式はチェックがオンでも元の長さで送ります。

同じ信号を何回受信したかと、家電の音量が何段階変わるかは一致するとは限りません。実際の家電で1段階ずつ動くことを確認してください。フレーム間隔と短押しの回数は、[Arduino-IRremoteのSony実装](https://github.com/Arduino-IRremote/Arduino-IRremote/blob/master/src/ir_Sony.hpp)を参考にしています。

0.1.4 では、通信状況と通信ログの表示領域を一定の高さにし、送信中・送信完了の表示切り替えでボタンの位置が上下する問題を修正しました。長い通信内容はログの枠内をスクロールして確認できます。

## このテストで確認できること

- HTTP 接続と `GET /messages` による直近の赤外線信号の読み出し。
- 受信した `format` / `freq` / `data` の検証と端末内保存。
- `POST /messages` による同じ信号の再送信。
- 空の応答、不正な応答、HTTP エラー、タイムアウトなどの画面・ログ表示。

Local API は「新しい信号を待つ API」ではありません。受信時刻や新規受信を示す値もないため、古い信号が返ることがあります。必ず元のリモコンを押してから読み出してください。同じボタンを押したときに同じ JSON が返っても正常です。

送信成功は Remo が HTTP リクエストを受け付けたことを示します。家電が実際に動いたかどうかは画面・動作を見て確認してください。USB 経由のデータ通信は使いません。Cloud API のトークンも不要です。

## 接続できない場合

- Remo の電源・IP アドレス・スマホと同じ LAN にいることを確認してください。
- VPN やゲスト Wi-Fi / AP 隔離がある場合は、LAN 内の端末同士が通信できる構成にしてください。
- 信号が空の場合は、リモコンを Remo に近づけ、ボタンを短く押してから再取得してください。
- Remo 本体から HTTP 404 が返る場合は、接続はできていますが受信データを取得できていません。元のリモコンを押してから再取得してください。404 の意味は公式仕様に明記されていないため、アプリは受信成功として扱いません。
- 本アプリでは Android の HTTP 通信を許可しています。Android 16 / targetSdk 36 では `INTERNET` 権限で LAN 通信を行います。端末側で LAN アクセス制限を有効にしている場合は、その設定も確認してください。

## 読み取り失敗時の診断

最新の HTTP 応答はアプリの私有領域 `files/remo-last-http-response.json` に保存します。JSON を読めなかった場合は、元の応答本文・HTTP ステータス・Content-Type・Server・受信バイト数・解析エラーの理由を `files/remo-last-read-error.json` にも保存します。後で 404 が返っても、直近の解析失敗の記録は残ります。記録失敗によって赤外線の受信や送信を止めることはありません。

共通の「機器・ボタンを登録、学習する」画面では、GETによる約20秒の取得待ちに限り、一時的な通信失敗と実機で確認した特定の未完了JSONを再確認します。波形の修復や送信の再試行はしません。最新の取得結果は `files/remo-last-receive-attempt.json` に記録し、HTTP応答がない通信エラーも区別して残します。取消後の遅い応答は取得結果へ採用しません。詳細は[共通機能の説明](../infrared/README.md)を参照してください。

デバッグ APK の診断記録は次のコマンドで取り出せます。実際に読み取りエラーが起きた後に実行してください。

```bash
adb exec-out run-as io.github.ninbyo02.remotest \
  cat files/remo-last-read-error.json > remo-read-error.json
```

## 公式資料

- [Nature Local API 仕様](https://local-swagger.nature.global/)：全リクエストに `X-Requested-With: curl` を付け、`GET /messages` と JSON body の `POST /messages` を使用します。
- [機種の確認方法](https://support.nature.global/hc/ja/articles/900003939086)：初代の型番は `Remo-01` です。nano は Local API 非対応です。
- [Android のローカルネットワーク権限](https://developer.android.com/privacy-and-security/local-network-permission)
