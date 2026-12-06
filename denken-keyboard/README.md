# 電験キーボード

電験の途中式をメモやチャットに入力する、独立したAndroid IME。LAMI本体の更新は不要です。

- **数式**：[Canon HS-1200TC](https://personal.canon.jp/product/business-tool/calc/design/hs1200)の数字・演算キー配置を基準に、最下段は `0・00・.・=`、右下は2段分の縦長 `＋`。x・y・√・二乗・j・θ・指数・左右カーソルも配置。πは「関数」タブにあります。
- **電気**：V・I・R・X・Z・P・Q・S・L・C・f、Ω・kΩ・MΩ・μF・mH・kW・kWhなど。
- **関数**：三角関数と逆三角関数、log・ln、立方根、絶対値、ギリシャ文字、比較記号。
- **英字**：a〜z、大文字切り替え。√2・√3は上部に常設。
- **カンマ**：全タブ共通の最下段に `,` キーを常設。表記モードを問わず半角カンマを入力します。
- √・括弧・関数は閉じ括弧まで入力し、その手前にカーソルを置きます。範囲選択した式も囲めます。閉じ括弧の直前で `)` を押すと、重複させず外へ進みます。
- 記号／ASCII切り替え（√ → `sqrt()`、× → `*`、θ → `theta`、Ω → `ohm`）。既存の文章は変換しません。
- 削除と左右キーは長押しで連続操作。「改行」は改行を入力します。「日本語↔」はタップで直前のキーボードへ戻り、長押しでOSのキーボード一覧を開きます。直前のキーボードへ戻れない場合は次のキーボード、それも利用できない場合は一覧を開きます。

プレーンテキストを入力します。計算・数式の組版・日本語変換は行いません。入力先が数値専用欄の場合、Androidや入力先アプリが記号を拒否することがあります。ASCII表記も入力先の数式パーサーの文法に合わせた調整が必要な場合があります。

通信権限、入力ログ、クリップボード参照はありません。保存するのは表記と振動の設定のみ。試し書き欄の内容をアプリ独自に永続化しません。

## ビルドと実機検証

JDK 21、Android SDK 36を使用します。

```sh
./gradlew :denken-keyboard:assembleDebug :denken-keyboard:lintDebug
./gradlew :denken-keyboard:connectedDebugAndroidTest
adb install -r denken-keyboard/build/outputs/apk/debug/denken-keyboard-debug.apk
adb shell ime enable io.github.ninbyo02.denkenkeyboard/.DenkenInputMethodService
adb shell ime set io.github.ninbyo02.denkenkeyboard/.DenkenInputMethodService
adb shell am start -n io.github.ninbyo02.denkenkeyboard/.MainActivity
```

通常はアプリアイコンから「① 有効にする」→「② 選択する」で設定します。普段のキーボードへは「日本語↔」から戻れます。

Gboardからは、左下寄りの地球儀キーを長押しし、一覧の「電験キーボード」を選択します。地球儀の通常タップは、Gboard内の登録言語の切り替えになる場合があります。地球儀が表示されない場合は、Gboardの「設定」→「言語切り替えキー」をオンにします。このキーは「絵文字キー」と排他表示です。

AndroidのEditableInputConnectionで括弧・選択範囲・ネスト・指数・削除・UTF-16のカーソル移動を検証します。表示上のCanon配列と縦長の＋、全タブのカンマ、00の入力、切り替えキーのタップ／長押しもテストします。
