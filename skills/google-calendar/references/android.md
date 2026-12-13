# Android実行の契約

- `calendar_read_image`: 同梱ML Kit日本語モデルで、利用者が添付した画像だけを端末内でOCRする。画像やOCR結果をモデルサーバーへ送信しない。
  小さい医療機関名は文字領域を切り抜いて拡大再読する。異なる候補を一つ目の名前に決めず、確認画面で原画像と照合する。医療機関名の確認状態は保存処理でも検証し、編集時に再確認する。元画像と照合済みの限られた誤読だけ補正する。
- `calendar_list`: READ_CALENDAR / WRITE_CALENDARを確認し、CalendarContract.CalendarsのACCOUNT_TYPEがcom.google、アクセス権がCONTRIBUTOR以上、SYNC_EVENTSが1の保存先だけを提示する。
- `calendar_create`: 確認した保存先を再検証し、CalendarContract.Eventsへタイトル・開始終了のUTCミリ秒・タイムゾーン・場所・説明を書き込む。日時は実在するものだけを受け付け、夏時間の欠落・重複時刻は自動補正しない。キャンセルや権限拒否では書き込まない。
  移動時間を入れる・追加する依頼も同じ登録経路で処理する。文章の「19日」は端末の今日以降で次に来る19日として解釈し、照会と同じ年月日ルールを使う。場所・メモは任意。既存の予定を移動・短縮せず、指定された開始・終了時刻の一件を追加する。
- `calendar_read`: READ_CALENDARだけを確認し、読み取り可能で同期が有効なcom.googleのカレンダーを対象にCalendarContract.Instancesを期間指定で照会する。読み取り専用の共有カレンダーも含める。指定期間に重なる予定を読み出し、削除・キャンセル済みを除外する。繰り返しの各回、日をまたぐ予定、UTC日付の終日予定を扱う。最大100件を表示し、省略があれば伝える。取得失敗を「予定なし」として扱わない。画面移動や取り消し後に遅れて返った予定を別の会話へ表示しない。
  「今週・来週・再来週」は端末の日付から月曜〜日曜の7日間を求める。「再来週」を「来週」に部分一致させない。週をまたぐ一覧では単日の終日予定にも日付を表示する。チャットモデルの選択にかかわらず同じ読み取り処理を使う。
- 保存は端末のCalendar Provider経由。端末へのGoogleアカウント追加とカレンダー同期の有効化が必要。OAuth用の独自APIキーは不要。保存内容の検証後、Events・Instances・Providerの変更を通知し、 `requestSync` を `SYNC_EXTRAS_MANUAL` / `SYNC_EXTRAS_EXPEDITED` 付きで要求する。AccountManagerから保存先アカウントが見える場合はそのアカウントを指定し、見えない場合はnullアカウントでカレンダー全体の同期を要求する。Androidは見えないアカウントを指定した要求を例外なしで無視するため、この違いを扱う。Googleカレンダー・Google同期アダプター・カレンダーProviderのpackage visibilityをmanifestへ宣言する。再試行で既存行を確認した場合も同様に更新を要求する。同期設定そのものは変更しない。同期要求失敗で保存を失敗扱いせず、オフラインやOS制限では反映が遅れることを明示する。
- 保存結果の「予定を開く」は `ACTION_VIEW`、保存済みEvents URI、`vnd.android.cursor.item/event` のMIME型、開始終了の定数キー、`FLAG_INCLUDE_STOPPED_PACKAGES` を明示する。Googleカレンダー、他の対応アプリを順に試し、イベント詳細の起動が拒否された場合は `time/<開始時刻>` / `time/epoch` の日付表示へ切り替える。UIは呼び出しの受理だけで成功扱いせず、呼び出し元がRESUMEDを離れることを短時間待ち、画面が切り替わらない初回起動では次の方法を自動で試す。待機中の二重タップを防ぎ、起動後にも同期要求を行う。編集・新規作成Intentでは代用しない。代替表示か起動失敗かを区別し、保存済みである事実を維持する。
- 同時保存を直列化し、再試行前に同一予定を確認する。保存後の確認に失敗した場合は「保存結果を確認できない」と伝え、未保存とは断定しない。保存開始後の画面移動でも結果を元のチャットへ記録する。
- 登録の対応範囲は日時を指定した単発予定。終日・繰り返しの新規作成、招待、クラウド同期完了の検証は未対応。照会では既存の終日・繰り返し予定にも対応する。

参照: [Calendar Provider](https://developer.android.com/identity/providers/calendar-provider)、[ML Kit日本語OCR](https://developers.google.com/ml-kit/vision/text-recognition/v2/android)。
