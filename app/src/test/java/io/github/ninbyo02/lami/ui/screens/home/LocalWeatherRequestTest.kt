package io.github.ninbyo02.lami.ui.screens.home

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalWeatherRequestTest {
    @Test
    fun `an explicit internet lookup of a local forecast is still a weather request`() {
        assertEquals(LocalWeatherRequest("横浜市", 1), localWeatherRequest("横浜市の明日の天気予報をネットで調べて"))
        assertEquals(LocalWeatherRequest("横浜市", 1), localWeatherRequest("横浜市の明日の天気予報をインターネットで検索してください"))
    }

    @Test
    fun `short rechecks preserve the previous forecast date across midnight`() {
        val previous = LocalWeatherTurnMemory("横浜市", LocalDate.of(2026, 12, 26), ZoneId.of("Asia/Tokyo"))
        val now = Instant.parse("2026-12-25T15:01:00Z")
        val refresh = LocalWeatherRequest("横浜市", 0, previous.date, previousForecast = previous)
        for (prompt in listOf("それ、最新？", "さっきの予報をもう一度確認して。", "古いデータじゃない？")) {
            assertEquals(prompt, refresh, localWeatherFollowupRequest(prompt, previous, now))
            assertNull(localWeatherRequest(prompt))
        }
        assertTrue(checkNotNull(localWeatherFollowupRequest("その予報、何時発表？", previous, now)).publicationOnly)
        assertNull(localWeatherFollowupRequest("明日の天気予報はネットで調べないで", previous, now))
    }

    @Test
    fun `recognizes locationless forecast without inventing a city`() {
        assertEquals(LocalWeatherRequest(null, 1), localWeatherRequest("明日の天気は"))
        assertEquals(LocalWeatherRequest(null, 0), localWeatherRequest("今日の天気を教えて"))
        assertEquals(LocalWeatherRequest(null, 0), localWeatherRequest("What's the weather here?"))
        assertEquals(LocalWeatherRequest(null, 1), localWeatherRequest("明日は晴れかどうか教えて。"))
        assertEquals(LocalWeatherRequest(null, 1), localWeatherRequest("布団を明日外に干しても大丈夫そう？"))
    }

    @Test
    fun `extracts only the place label from Japanese and English questions`() {
        val examples = mapOf(
            "東京の明日の天気" to LocalWeatherRequest("東京", 1),
            "明日の東京の天気" to LocalWeatherRequest("東京", 1),
            "京都市は明日雨が降る？" to LocalWeatherRequest("京都市", 1),
            "札幌の明後日の降水確率を教えて" to LocalWeatherRequest("札幌", 2),
            "今の東京都新宿区の気温は？" to LocalWeatherRequest("東京都新宿区", 0),
            "札幌のきょうの天気は？" to LocalWeatherRequest("札幌", 0),
            "What's the forecast in Tokyo tomorrow?" to LocalWeatherRequest("Tokyo", 1),
            "Temperature in New York the day after tomorrow, please." to LocalWeatherRequest("New York", 2),
        )
        for ((prompt, expected) in examples) {
            assertEquals(prompt, expected, localWeatherRequest(prompt))
        }
    }

    @Test
    fun `retains the prior forecast day when a city answers a region question`() {
        val genericQuestion = "どの地域の天気を知りたいですか？ 市区町村を教えてください。"
        val assistant = "取得状況　地域の指定が必要\n\n$genericQuestion"
        val user = "明日の天気は"
        assertEquals(LocalWeatherRequest("東京", 1), localWeatherRequest("東京です。", user, assistant))
        assertEquals(LocalWeatherRequest("京都市", 1), localWeatherRequest("京都市でお願いします", user, assistant))
        assertNull(localWeatherRequest("東京です。", user, genericQuestion))
        assertNull(localWeatherRequest("東京です。", user, "ほかに質問はありますか？"))
        assertNull(localWeatherRequest("東京です。", "旅行したい", assistant))
        assertNull(localWeatherRequest("東京です。", "天気予報アプリの通知は何時ごとに設定できますか？", assistant))
        assertNull(localWeatherRequest("東京です。", "天気予報が掲載されるのは何時ですか？", assistant))
        assertNull(localWeatherRequest("東京です。", "「明日の天気は？」を英訳して。", assistant))
        assertNull(localWeatherRequest("顧客の秘密プロジェクトです。", user, assistant))
        assertNull(localWeatherRequest("東京です。"))
    }

    @Test
    fun `keeps explicit unsupported dates outside the forecast range`() {
        for (prompt in listOf(
            "昨日の東京の天気は？",
            "11月20日の気温を教えて",
            "来週の京都市の天気は？",
            "明日と明後日の東京の天気は？",
            "What was the temperature in Tokyo yesterday?",
            "What is the forecast for Tokyo next Monday?",
        )) {
            assertEquals(prompt, -1, localWeatherRequest(prompt)?.dayOffset)
        }
    }

    @Test
    fun `does not treat quoted educational or creative text as a forecast query`() {
        for (prompt in listOf(
            "「明日の東京の天気は？」を英訳して",
            "東京の天気を題材に小説を書いて",
            "映画の題名は明日の天気？",
            "明日の天気を教えて、という文を校正して",
            "明日の天気について架空の例文を作って",
            "東京の気温の測り方を教えて",
            "今日はいい天気ですね。",
            "雨の日にどんな服を着るべきですか？",
            "Why does it rain?",
            "Translate 'weather in Tokyo tomorrow' into Japanese",
            "Will it rain tomorrow in Lima? I need that question reworded.",
            "Tell me about Tokyo",
        )) {
            assertNull(prompt, localWeatherRequest(prompt))
        }
    }

    @Test
    fun `extracts forecast arguments from indirect questions selected by Laya`() {
        assertEquals(LocalWeatherRequest(null, 1), localWeatherRequestAfterLaya("明日は傘いる？"))
        assertEquals(LocalWeatherRequest("福岡", 2), localWeatherRequestAfterLaya("福岡の明後日は上着いる？"))
        assertEquals(LocalWeatherRequest("京都市", 1), localWeatherRequestAfterLaya("京都市では明日は外干しできそう？"))
        assertEquals(LocalWeatherRequest("横浜", 1), localWeatherRequestAfterLaya("品川から横浜へ明日行くんだけど、傘いる？"))
        assertEquals(LocalWeatherRequest("宇都宮", 1), localWeatherRequestAfterLaya("あしたの宇都宮の天気を短く聞かせて。"))
        assertEquals(LocalWeatherRequest("Osaka", 1), localWeatherRequestAfterLaya("Do I need an umbrella in Osaka tomorrow?"))
        assertEquals(-1, localWeatherRequestAfterLaya("来週は傘が必要？")?.dayOffset)
        assertEquals(LocalWeatherRequest("長崎", 2), localWeatherRequestAfterLaya("あさっての長崎、晴れかどうか教えて。"))
        assertEquals(LocalWeatherRequest("千葉", 0), localWeatherRequestAfterLaya("今日の千葉の予報、短く聞かせて。"))
        assertEquals(LocalWeatherRequest(null, 0), localWeatherRequestAfterLaya("きょうは布団を外に干して出かけても大丈夫？"))
        assertEquals(LocalWeatherRequest(null, 1), localWeatherRequestAfterLaya("明日の朝、雪に当たりそう？"))
        assertEquals(
            LocalWeatherRequest("沖縄", 0),
            localWeatherRequestAfterLaya("沖縄の今日の降水確率を教えてから、割合の意味も説明して。"),
        )
        assertNull(localWeatherRequestAfterLaya("今日の天気を教えて、という言葉の意味を説明して。"))
        assertNull(localWeatherRequestAfterLaya("布団を干し方の例文で説明して。"))
    }

    @Test
    fun `retains explicitly named locations around forecast dates and keeps past days unsupported`() {
        assertEquals(
            LocalWeatherRequest("金沢", 1),
            localWeatherRequestAfterLaya("金沢の明日はどのくらい冷える？ 朝の気温も教えて。"),
        )
        assertEquals(
            LocalWeatherRequest("松江", 2),
            localWeatherRequestAfterLaya("あさっての松江、午後の天気を聞かせて。"),
        )
        assertEquals(
            LocalWeatherRequest("Helsinki", 2),
            localWeatherRequestAfterLaya("What will the high temperature be for the day after tomorrow in Helsinki?"),
        )
        assertEquals(-1, localWeatherRequestAfterLaya("先日と同じ日付で、福島の予報もお願い。")?.dayOffset)
    }

    @Test
    fun `uses confirmed region and date only for concise weather follow-ups`() {
        val date = LocalDate.parse("2026-11-18")
        val zone = ZoneId.of("Asia/Tokyo")
        val now = Instant.parse("2026-11-17T10:30:00Z")
        val memory = LocalWeatherTurnMemory("京都", date, zone)
        assertEquals(LocalWeatherRequest("京都", 2), localWeatherFollowupRequest("じゃあ明後日は？", memory, now))
        assertEquals(LocalWeatherRequest("京都", 1), localWeatherFollowupRequest("How about tomorrow instead?", memory, now))
        assertEquals(LocalWeatherRequest("京都", 2), localWeatherFollowupRequest("では明後日の最高気温は？", memory, now))
        assertEquals(LocalWeatherRequest("横須賀市", 1, date), localWeatherFollowupRequest("横須賀市に変えて。", memory, now))
        assertEquals(LocalWeatherRequest("大阪", 1, date), localWeatherFollowupRequest("じゃあ大阪の気温は？", memory, now))
        assertEquals(LocalWeatherRequest("Yokosuka", 1, date), localWeatherFollowupRequest("Switch to Yokosuka.", memory, now))
        assertEquals(LocalWeatherRequest("京都", 1, date), localWeatherFollowupRequest("何度まで上がる？", memory, now))
        assertEquals(LocalWeatherRequest("京都", 1, date), localWeatherFollowupRequest("それじゃ気温は？", memory, now))
        assertEquals(LocalWeatherRequest("京都", 1, date), localWeatherFollowupRequest("それでは降水確率は？", memory, now))
        assertEquals(LocalWeatherRequest("京都", 1, date), localWeatherFollowupRequest("How hot will it get?", memory, now))
        assertEquals(LocalWeatherRequest("京都", 1, date), localWeatherFollowupRequest("What will the high temperature be?", memory, now))
        assertEquals(LocalWeatherRequest("京都", 1, date), localWeatherFollowupRequest("How low will it get?", memory, now))
        assertEquals(LocalWeatherRequest("京都", -1), localWeatherFollowupRequest("じゃあ来週は？", memory, now))
        assertNull(localWeatherFollowupRequest("明日の大阪の天気は？", memory, now))
        assertNull(localWeatherFollowupRequest("明日の天気は？", memory, now))
        assertNull(localWeatherFollowupRequest("長野です。", memory, now))
        assertNull(localWeatherFollowupRequest("Then do it.", memory, now))
        assertNull(localWeatherFollowupRequest("Then Call Grandma.", memory, now))
        assertNull(localWeatherFollowupRequest("How about playing music?", memory, now))
        assertEquals(LocalWeatherRequest("京都", -1), localWeatherFollowupRequest("What about six days ago?", memory, now))
        assertEquals(LocalWeatherRequest("京都", -1), localWeatherFollowupRequest("Then two weeks from now?", memory, now))
    }

    @Test
    fun `a date correction keeps the forecast location and distinguishes calendar and relative days`() {
        val date = LocalDate.parse("2026-11-18")
        val now = Instant.parse("2026-11-17T10:30:00Z")
        val japan = LocalWeatherTurnMemory("四日市市", date, ZoneId.of("Asia/Tokyo"))
        val england = LocalWeatherTurnMemory("Newcastle", date, ZoneId.of("Europe/London"))
        assertEquals(LocalWeatherRequest("四日市市", 2), localWeatherFollowupRequest("明日じゃなくてさ、あさってにしたらどうなる？", japan, now))
        assertEquals(LocalWeatherRequest("四日市市", 0), localWeatherFollowupRequest("いや、明日ではなく、今日の方でお願い。", japan, now))
        assertEquals(LocalWeatherRequest("四日市市", -1), localWeatherFollowupRequest("明日じゃなくて、来週はどうかな？", japan, now))
        assertEquals(LocalWeatherRequest("四日市市", 2), localWeatherFollowupRequest("訂正。今日のじゃなくて、あさってで見てもらっていいですか？", japan, now))
        assertEquals(LocalWeatherRequest("四日市市", 2), localWeatherFollowupRequest("じゃあ、明後日にするとどうですか？", japan, now))
        assertEquals(LocalWeatherRequest("四日市市", 1), localWeatherFollowupRequest("同じ場所で、今日のじゃなくて明日の天気を見せて。", japan, now))
        assertEquals(LocalWeatherRequest("四日市市", 2), localWeatherFollowupRequest("地域はそのままで、あさっての予報を調べてください。", japan, now))
        assertNull(localWeatherFollowupRequest("同じ場所で、今日のじゃなくて「明日の天気」と書いて。", japan, now))
        assertNull(localWeatherFollowupRequest("同じ場所で、明日とあさっての予報を見せて。", japan, now))
        assertNull(localWeatherFollowupRequest("同じ場所で、明日の横浜の天気を見せて。", japan, now))
        assertEquals(LocalWeatherRequest("四日市市", 2), localWeatherFollowupRequest("あ、今日は出かけないことになった。あさってのほうを見られますか？", japan, now))
        assertEquals(LocalWeatherRequest("Newcastle", 2), localWeatherFollowupRequest("Oh wait, can we do the next day instead, the day after tomorrow?", england, now))
        assertEquals(LocalWeatherRequest("Newcastle", 2), localWeatherFollowupRequest("Not tomorrow, the day after tomorrow, please.", england, now))
        assertEquals(LocalWeatherRequest("Newcastle", 0), localWeatherFollowupRequest("Today instead of tomorrow?", england, now))
        assertEquals(LocalWeatherRequest("Newcastle", 1), localWeatherFollowupRequest("Could we make that for tomorrow rather than today? Still the same town.", england, now))
        assertEquals(LocalWeatherRequest("Newcastle", 1), localWeatherFollowupRequest("Actually, I won't be there today. Can you do tomorrow for the same place?", england, now))
        assertEquals(LocalWeatherRequest("Newcastle", 2, date.plusDays(1)), localWeatherFollowupRequest("Could we move it to the following day instead?", england, now))
        assertEquals(LocalWeatherRequest("四日市市", 1, date.plusDays(1)), localWeatherFollowupRequest("翌日ならどう？", japan, Instant.parse("2026-11-17T15:10:00Z")))
        assertEquals(LocalWeatherRequest("四日市市", 2, date.plusDays(1)), localWeatherFollowupRequest("日付を一日後ろにずらしてもらえますか？", japan, now))
        assertEquals(LocalWeatherRequest("四日市市", 0, date.minusDays(1)), localWeatherFollowupRequest("日付を１日前にずらして。", japan, now))
        assertEquals(LocalWeatherRequest("Newcastle", 0, date.minusDays(1)), localWeatherFollowupRequest("Could we make it one day earlier?", england, now))
        assertEquals(LocalWeatherRequest("Newcastle", -1, date.plusDays(2)), localWeatherFollowupRequest("Then the next day?", england.copy(date = date.plusDays(1)), now))
        for (prompt in listOf("明日じゃなくて。", "明日かあさって？", "予定を一日後ろにずらして。", "Tomorrow, today?", "Could you remind me tomorrow instead?")) {
            assertNull(prompt, localWeatherFollowupRequest(prompt, japan, now))
            assertNull(prompt, localWeatherFollowupRequest(prompt, japan.copy(place = null, awaitingPlace = true), now))
        }
        assertNull(localWeatherRequest("明日じゃなくて、あさってにしたらどうなる？"))
        assertNull(localWeatherRequest("Oh wait, can we do the next day instead, the day after tomorrow?"))
        assertNull(localWeatherFollowupRequest("Turn on the TV. Tomorrow?", england, now))
    }

    @Test
    fun `a conversational place reply or correction keeps the original forecast date`() {
        val date = LocalDate.parse("2026-11-18")
        val now = Instant.parse("2026-11-17T10:30:00Z")
        val zone = ZoneId.of("Asia/Tokyo")
        val pending = LocalWeatherTurnMemory(null, date, zone, awaitingPlace = true)
        val completed = LocalWeatherTurnMemory("諏訪市", date, zone)
        assertEquals(LocalWeatherRequest("釜石市", 1, date), localWeatherFollowupRequest("あ、そうそう。釜石市でお願いします。", pending, now))
        assertEquals(LocalWeatherRequest("釜石市", 1, date), localWeatherFollowupRequest("あ、じゃあ釜石市でお願いします。", pending, now))
        assertEquals(LocalWeatherRequest("笠岡市", 1, date), localWeatherFollowupRequest("ええと、笠岡市でお願いします。", pending, now))
        assertEquals(LocalWeatherRequest("富里市", 1, date), localWeatherFollowupRequest("あ、富里市のことです。お願いします。", pending, now))
        assertNull(localWeatherFollowupRequest("富里市のことです。お願いします。", completed, now))
        assertNull(localWeatherFollowupRequest("あ、出典のことです。お願いします。", pending, now))
        assertNull(localWeatherFollowupRequest("あ、明日のことです。お願いします。", pending, now))
        assertEquals(LocalWeatherRequest("Santa Fe", 1, date), localWeatherFollowupRequest("In Santa Fe, if that helps.", pending.copy(timeZone = ZoneId.of("America/Denver")), now))
        assertEquals(LocalWeatherRequest("Porto", 1, date), localWeatherFollowupRequest("Oh, then in Porto.", pending, now))
        assertEquals(LocalWeatherRequest("Chester", 1, date), localWeatherFollowupRequest("That's in Chester, please.", pending, now))
        assertEquals(LocalWeatherRequest("岡谷市", 1, date), localWeatherFollowupRequest("あ、ごめん。岡谷市のほうだった。日付はさっきのままでお願い。", completed, now))
        assertEquals(LocalWeatherRequest("Dundalk", 1, date), localWeatherFollowupRequest("Ah, I meant Dundalk, sorry. Same day as before.", completed.copy(place = "Drogheda", timeZone = ZoneId.of("Europe/Dublin")), now))
        assertEquals(LocalWeatherRequest("Dundalk", 1, date), localWeatherFollowupRequest("Ah, I meant in Dundalk.", completed, now))
        assertEquals(LocalWeatherRequest("Volos", 1, date), localWeatherFollowupRequest("Same day, but could you do Volos instead?", completed, now))
        assertEquals(LocalWeatherRequest("Zlín", 1, date), localWeatherFollowupRequest("Could you check in Zlín instead, for the same day?", completed, now))
        assertEquals(LocalWeatherRequest("Zlín", 1, date), localWeatherFollowupRequest("Could you check in Zli\u0301n instead, on the same date?", completed, now))
        assertEquals(LocalWeatherRequest("St Albans", 1, date), localWeatherFollowupRequest("Could you check in St Albans, on the same day?", completed, now))
        assertNull(localWeatherFollowupRequest("Could you put ‘in Zlín’ into the title for the same day?", completed, now))
        assertEquals(LocalWeatherRequest("Santa Fe", 1, date), localWeatherFollowupRequest("Keep the date, but could you check in Santa Fe instead?", completed, now))
        assertEquals(LocalWeatherRequest("滑川市", 1, date), localWeatherFollowupRequest("場所だけ変更で、滑川市で調べてもらえますか。日はさっきと同じです。", completed, now))
        assertEquals(LocalWeatherRequest("Växjö", 1, date), localWeatherFollowupRequest("I said Ljungby, but the trip is actually to Växjö. Could you check there for that same day?", completed.copy(place = "Ljungby", timeZone = ZoneId.of("Europe/Stockholm")), now))
        assertNull(localWeatherFollowupRequest("あ、花巻市でした。地名の漢字だけ直してね、天気は調べなくて大丈夫。", pending, now))
        assertNull(localWeatherFollowupRequest("Actually, what about Movie Night?", completed, now))
        assertNull(localWeatherFollowupRequest("Ah, I meant Movie Night.", completed, now))
        assertNull(localWeatherFollowupRequest("Same day, but could you do Movie Night instead?", completed, now))
        assertNull(localWeatherFollowupRequest("Could you do Volos instead?", completed, now))
        assertNull(localWeatherFollowupRequest("Same day, but pronounce Volos instead?", completed, now))
        assertNull(localWeatherFollowupRequest("That's in the forecast.", pending, now))
        for (prompt in listOf("Oh, Today.", "Wait, Tonight.", "Sorry, Yesterday.", "Oh, Source please.", "Actually, Publication time.")) {
            assertNull(prompt, localWeatherFollowupRequest(prompt, pending, now))
        }
        assertNull(localWeatherRequest("あ、ごめん。岡谷市のほうだった。日付はさっきのままでお願い。"))
    }

    @Test
    fun `keeps the same calendar date across midnight and rejects expired dates`() {
        val date = LocalDate.parse("2026-11-18")
        val zone = ZoneId.of("Asia/Tokyo")
        val memory = LocalWeatherTurnMemory("京都", date, zone)
        val afterMidnight = Instant.parse("2026-11-17T15:10:00Z")
        assertEquals(LocalWeatherRequest("京都", 0, date), localWeatherFollowupRequest("最高気温は？", memory, afterMidnight))
        val nextDay = Instant.parse("2026-11-18T15:10:00Z")
        assertEquals(LocalWeatherRequest("京都", -1, date), localWeatherFollowupRequest("最高気温は？", memory, nextDay))
    }

    @Test
    fun `app-owned clarification accepts place answers without treating gratitude as a city`() {
        val date = LocalDate.parse("2026-11-18")
        val zone = ZoneId.of("Asia/Tokyo")
        val now = Instant.parse("2026-11-17T10:30:00Z")
        val memory = LocalWeatherTurnMemory(null, date, zone, awaitingPlace = true)
        assertEquals(LocalWeatherRequest("長野", 1, date), localWeatherFollowupRequest("長野で。", memory, now))
        assertEquals(LocalWeatherRequest("Fukuoka", 1, date), localWeatherFollowupRequest("In Fukuoka.", memory, now))
        assertEquals(LocalWeatherRequest("fukuoka", 1, date), localWeatherFollowupRequest("fukuoka", memory, now))
        assertEquals(LocalWeatherRequest("New York", 1, date), localWeatherFollowupRequest("New York, please.", memory, now))
        assertNull(localWeatherFollowupRequest("Thanks, please.", memory, now))
        assertNull(localWeatherFollowupRequest("In case of rain.", memory, now))
        assertNull(localWeatherFollowupRequest("In simple Japanese.", memory, now))
        assertNull(localWeatherFollowupRequest("Stop.", memory, now))
        assertNull(localWeatherFollowupRequest("Never mind.", memory, now))
        assertNull(localWeatherFollowupRequest("Find my photos.", memory, now))
        assertNull(localWeatherFollowupRequest("Source label only.", memory, now))
        assertNull(localWeatherFollowupRequest("Just the link again, please.", memory, now))
        assertNull(localWeatherFollowupRequest("Let's talk football.", memory, now))
        assertNull(localWeatherFollowupRequest("明日はどう？", memory, now))
    }

    @Test
    fun `checks that the app asked for a location before consuming a city reply`() {
        val question = "取得状況　地域の指定が必要\n\n天気を知りたい市区町村名を教えてください。"
        assertEquals(LocalWeatherRequest("札幌", 1), pendingLocalWeatherLocationRequest("札幌です。", "明日は傘いる？", question))
        assertNull(pendingLocalWeatherLocationRequest("札幌です。", "明日は傘いる？", "市区町村名を教えてください。"))
        assertNull(pendingLocalWeatherLocationRequest("札幌です。", "どこへ旅行しよう？", question))
        assertNull(pendingLocalWeatherLocationRequest("札幌です。", "来週の天気は？", question))
        assertEquals(LocalWeatherRequest("new york", 1), pendingLocalWeatherLocationRequest("new york", "明日は傘いる？", question))
        assertEquals(LocalWeatherRequest("笠岡市", 1), pendingLocalWeatherLocationRequest("ええと、笠岡市でお願いします。", "明日は傘いる？", question))
        assertEquals(LocalWeatherRequest("富里市", 1), pendingLocalWeatherLocationRequest("あ、富里市のことです。お願いします。", "明日は傘いる？", question))
        assertEquals(LocalWeatherRequest("Chester", 1), pendingLocalWeatherLocationRequest("That's in Chester, please.", "明日は傘いる？", question))
        assertNull(pendingLocalWeatherLocationRequest("Source label only.", "明日は傘いる？", question))
    }

    @Test
    fun `blocks unsupported actions and respects a reliable Laya decision`() {
        for (prompt in listOf(
            "天気予報アプリを起動して",
            "傘の選び方を教えて",
            "明日の天気を英訳して",
            "明日の天気を話題にメッセージを作って",
            "朝の通勤前に天気を確認するようリマインドして。",
        )) {
            assertNull(prompt, localWeatherRequestAfterLaya(prompt))
        }
        val direct = LocalWeatherRequest("東京", 1)
        val indirect = LocalWeatherRequest(null, 2)
        assertEquals(indirect, confirmedLayaWeatherRequest(null, indirect, true))
        assertEquals(direct, confirmedLayaWeatherRequest(direct, direct, null))
        assertNull(confirmedLayaWeatherRequest(direct, direct, false))
        assertNull(confirmedLayaWeatherRequest(null, indirect, null))
        assertNull(confirmedLayaWeatherRequest(direct, null, true))
    }

    @Test
    fun `keeps metadata questions and actions involving forecast text or images outside forecast lookup`() {
        val memory = LocalWeatherTurnMemory("横浜", LocalDate.of(2026, 11, 18), ZoneId.of("Asia/Tokyo"))
        val now = Instant.parse("2026-11-17T10:30:00Z")
        for (prompt in listOf(
            "一日に何回、佐賀の天気予報は更新されますか？",
            "東京の予報の発表は一日何回ですか？",
            "天気予報は毎日何時に出ますか？",
            "For the weather bulletin in Klagenfurt, what's the normal publication time in the morning?",
            "When does the agency usually put up its forecast for tomorrow in Cottbus?",
            "How do you pronounce Växjö? That's the name you used in the forecast just now.",
            "Can you pronounce the name ‘Neuchâtel’ from your weather answer? No need for the rest.",
            "Is ‘rain later on in Tartu’ natural English for a subtitle? Keep it short.",
            "明日の網走は8度って天気アプリに出てる。華氏では何度？",
            "The forecast says 12°C. What's that in Fahrenheit?",
            "I'll check the forecast for Amiens myself. Can you add an umbrella to my packing list for tomorrow?",
            "島原市の翌日の天気って何時発表なんだろう。知りたいのは発表のタイミングです。",
            "明日の高崎の天気が知りたいんだけど、予報を探すなら朝何時ごろに見に行けば新しいのが出てる？ 今の予報は大丈夫。",
            "明日の予報を出さなくていいよ。気象のページって次の更新いつなの？",
            "四日市市の天気予報が掲載されるのは何時ですか？",
            "予報の更新っていつ？ あと、発表元も教えて。",
            "鹿児島市では、毎朝何時から新しい天気予報が確認できますか。",
            "いつから最新の天気予報が見られますか？",
            "毎朝、横浜の天気予報を教えて。",
            "カレンダーに明後日の金沢の天気を確認する予定を入れて。",
            "盛岡市の明日の天気をあとで調べるタスクを追加してください。",
            "鳥取市の明日の予報は自分で見ます。忘れないように旅行の持ち物メモの末尾に『天気確認』って書いて。",
            "次に『小樽の今の天気』と聞いたら調べて。今はメモだけでいい。",
            "明日の天気の通知だけミュートして。",
            "福岡に雨は降りますか、という文章をひらがなで書き直して。",
            "川崎市の明日の天気はどうですか？ 今の文を放送用の丁寧な口調に整えて。",
            "明日の東京は雨というこのセリフを字幕向けに短くして。",
            "この予報文を、降水確率の表にして。",
            "この予報を表にして。",
            "天気予報の表示で、降水確率と降水量は何が違う？",
            "明日の降水確率と湿度が予報画面で別々に載る理由は？",
            "予報の『一時雨』と『時々雨』の違いは？",
            "降水確率40%なら全体の4割の地域で雨が降るということですか？",
            "館山市の明日の天気は、手元の予報だと最高15度で北風6メートル。『北風』って北から吹いてくるほうだっけ？",
            "広島市の天気予報で降水確率が40%なら、全体の4割の地域で雨が降るということですか？",
            "天気のスクショを写真アプリから探して。",
            "昨日の天気予報の履歴を表示して。",
            "三島市の今日の天気予報、前にどのサイトを見たかだけ思い出して。",
            "前の天気予報の出典を教えてください。",
            "ええと、前の天気予報の出典は何ですか？",
            "その天気予報、出典は何ですか？",
            "Wind and rain in tomorrow's Osaka forecast are a sample scenario. Write a short haiku.",
            "Write a short poem about rain in a forecast for Seattle tomorrow.",
            "Write a radio drama about today's weather forecast in Dublin.",
            "Format this forecast text as a table.",
            "Can you format the earlier weather forecast as a table?",
            "Can you make a table from these figures for tomorrow's weather in Brno: cloudy, low 2°C, high 7°C?",
            "明日の伊勢市は晴れ、最高17度、夜は冷えるってメモしたよ。この三つを読み上げやすい一文にできる？",
            "My note for Lund says light showers, 8 degrees, and a 30% chance of rain. Could you turn those figures into a single line for the group chat?",
            "Does ‘heavy rain developing tomorrow in Braga’ sound right in English? I'm proofreading the caption.",
            "Find the screenshot of tomorrow's weather in my camera roll.",
            "Find yesterday's forecast in my archive.",
            "How often is the Liverpool forecast refreshed?",
            "What time will the forecast in Dover be posted?",
            "Does the weather forecast in Girona come out at the same time each day?",
            "At what times does the regional office publish weather forecasts for Galway?",
            "Is there a regular release schedule for tomorrow's weather forecast in Leuven?",
            "Can you tell me when to publish my weather forecast?",
            "Can you tell me how to display the forecast in my app?",
            "Will it snow in Albany tomorrow? Can you make that question sound natural in Japanese?",
            "Will it snow in Albany tomorrow? Make that sound more formal.",
            "What does a 40 percent chance of rain in tomorrow's forecast actually mean?",
            "Does 60% rain in the Delft forecast mean it will rain for 60% of the day?",
            "The Delft weather forecast I have says 40 percent chance of rain. What does the 40 percent measure?",
            "Add a task to check the forecast for Bari tomorrow.",
            "Put 'check the forecast for Wellington tomorrow' on my to-do list.",
            "Could you repeat just the source label from the weather forecast you gave for Bari earlier?",
            "What's the source of your weather forecast for Paris?",
            "Um, what's the source of your weather forecast for Paris?",
            "Can you cite the weather forecast you just used for Tokyo?",
            "Oh, could you cite the forecast you just used for Tokyo?",
            "Will it rain in Prague tomorrow? No need to look it up.",
            "Could you get the latest outlook for our stock tomorrow?",
            "Add a quick ‘weather for Lincoln’ note to the trip plan, yeah? I'll do the actual checking tomorrow morning.",
            "Weather reports help people plan outdoor events.",
            "レインコートと傘が玄関にあります。",
        )) {
            assertNull(prompt, localWeatherRequest(prompt))
            assertNull(prompt, localWeatherRequestAfterLaya(prompt))
            val lead = if (prompt.first().isUpperCase() && prompt.first().code < 128) "Then " else "では"
            assertNull(prompt, localWeatherFollowupRequest("$lead$prompt", memory, now))
        }
        assertEquals(-1, localWeatherRequestAfterLaya("What was the weather in Osaka four days ago?")?.dayOffset)
        assertEquals(-1, localWeatherRequestAfterLaya("What was the weather a couple of days back in Dublin?")?.dayOffset)
        assertEquals(
            LocalWeatherRequest("岡崎市", 0),
            localWeatherRequestAfterLaya("岡崎市で用事があるので今日の天気を教えて。"),
        )
        assertEquals(
            LocalWeatherRequest("Boston", 1),
            localWeatherRequestAfterLaya("Will it rain in Boston tomorrow? Please answer in simple Japanese."),
        )
        assertEquals(
            LocalWeatherRequest("京都", 1),
            localWeatherRequestAfterLaya("京都の明日の気温を教えてから、数値の意味も解説して。"),
        )
        assertEquals(
            LocalWeatherRequest("東京", 1),
            localWeatherRequestAfterLaya("明日の東京の天気を、ひらがなだけで答えて。"),
        )
    }

    @Test
    fun `keeps requests for forecast facts with language layout and explanations`() {
        val examples = mapOf(
            "明日の東京の天気と、この予報が発表された時刻を教えて。" to LocalWeatherRequest("東京", 1),
            "今日の熊本市の天気予報を確認して、いつ発表されたものかも書いて。" to LocalWeatherRequest("熊本市", 0),
            "小松市の明日の天気予報を調べて。あわせて、次の更新はいつかも分かる範囲で教えて。" to LocalWeatherRequest("小松市", 1),
            "予報の更新っていつ？ あと、横浜市の明日の天気そのものも調べて。" to LocalWeatherRequest("横浜市", 1),
            "明日、甲府に車で行くんだけど、朝は雪になりそう？ 予報が次に更新される時間も分かればお願い。" to LocalWeatherRequest("甲府", 1),
            "あした三条市で朝から外にいるんだけど雪はありそうかな。ついでに次の予報が出る時間も分かったら教えて。" to LocalWeatherRequest("三条市", 1),
            "明日小諸で子どもの試合があってさ、風は強そう？ みんなに送れるように短く教えて。" to LocalWeatherRequest("小諸", 1),
            "明日屋内で試合があるけど、風は強そう？" to LocalWeatherRequest(null, 1),
            "宮古市は明日晴れるって朝に見たんだけど、念のため最新の予報を見て雨の可能性を教えてくれる？" to LocalWeatherRequest("宮古市", 1),
            "八王子で明日出かけるんだけど、雨の確率どれくらい？ その数字の読み方もざっくり知りたいな。" to LocalWeatherRequest("八王子", 1),
            "午前中に四日市市で用事があります。今日の天気はどうですか？" to LocalWeatherRequest("四日市市", 0),
            "明後日、松江市の降水確率ってどれくらい？ パーセントの意味も子ども向けに説明してほしい。" to LocalWeatherRequest("松江市", 2),
            "宇部市の明日の降水確率を調べたうえで、その数値がどういう意味かも説明してください。" to LocalWeatherRequest("宇部市", 1),
            "明日の東京の天気を教えて。この予報が発表された時刻も書いて。" to LocalWeatherRequest("東京", 1),
            "あさっての松浦市の予報を確認して、発表された時刻も教えてください。" to LocalWeatherRequest("松浦市", 2),
            "五條市の今日の予報は？" to LocalWeatherRequest("五條市", 0),
            "札幌の明日は8度と聞いたけど、最新の天気予報を見て。気温は華氏で教えて。" to LocalWeatherRequest("札幌", 1),
            "東京の明日の天気を調べて、この予報を要約して。" to LocalWeatherRequest("東京", 1),
            "さっきの津市の明日の天気予報は古いかもしれないので、最新の予報を調べ直して。" to LocalWeatherRequest("津市", 1),
            "さっきの予報では雨って言ってたけど、明日の長浜市は今も同じ？ 更新されてたら新しい見通しを教えて。" to LocalWeatherRequest("長浜市", 1),
            "前はくもりって聞いたけど、藤枝市の明日の予報、変わったか調べてもらえる？" to LocalWeatherRequest("藤枝市", 1),
            "今日は富士市の天気どうなりそう。家族のチャットに貼るから、最高気温も入れて二行くらいで。" to LocalWeatherRequest("富士市", 0),
            "明日の東京の天気を教えて。答えは英語にして。" to LocalWeatherRequest("東京", 1),
            "横浜の明日の降水確率を表にして。" to LocalWeatherRequest("横浜", 1),
            "Can you make a table of tomorrow's weather in Brno?" to LocalWeatherRequest("Brno", 1),
            "京都の明日の気温を教えてから、数値の意味も解説して。" to LocalWeatherRequest("京都", 1),
            "明日の四日市市は何時に雨が降りますか？" to LocalWeatherRequest("四日市市", 1),
            "Will it rain in Boston tomorrow? Please explain what the chance of rain means." to LocalWeatherRequest("Boston", 1),
            "Will it rain in Delft tomorrow? What does a 40 percent chance represent?" to LocalWeatherRequest("Delft", 1),
            "Check the forecast for La Rochelle tomorrow, then tell me when the next bulletin is normally published." to LocalWeatherRequest("La Rochelle", 1),
            "What will the weather actually be like in Hasselt tomorrow? While you're at it, see if the bulletin says when the next update is due." to LocalWeatherRequest("Hasselt", 1),
            "Do I need a raincoat in Graz tomorrow? Check the forecast and if it mentions the next update, tell me when that is too." to LocalWeatherRequest("Graz", 1),
            "Our ferry leaves Pula tomorrow. Roughly how warm will it get, and could you make it clear whether you mean °C?" to LocalWeatherRequest("Pula", 1),
            "My phone said dry for Lahti tomorrow, but it hasn't refreshed all afternoon. Could you get the latest outlook and see if we still look dry?" to LocalWeatherRequest("Lahti", 1),
            "Can you see what odds of rain they're giving Nancy for tomorrow, and tell me how to interpret the number?" to LocalWeatherRequest("Nancy", 1),
            "What's the weather doing in Stavanger tomorrow? Give me one line I can read out in the car." to LocalWeatherRequest("Stavanger", 1),
            "You said there'd be showers in Oxford tomorrow. Has that forecast changed since then? Could you check it again?" to LocalWeatherRequest("Oxford", 1),
            "We have a picnic in Viborg tomorrow. What's the chance of rain there, and what does that percentage tell us?" to LocalWeatherRequest("Viborg", 1),
            "I've got an outdoor rehearsal in Kilkenny tomorrow. When is the rain supposed to start?" to LocalWeatherRequest("Kilkenny", 1),
            "Could you pull up tomorrow's weather for Colmar? A short morning and afternoon table would be plenty." to LocalWeatherRequest("Colmar", 1),
            "Look up tomorrow's forecast for Potsdam and present the latest temperatures and conditions in two columns." to LocalWeatherRequest("Potsdam", 1),
            "Find tomorrow's chance of precipitation in Linz and explain what that probability represents." to LocalWeatherRequest("Linz", 1),
            "Get tomorrow's weather forecast for Innsbruck and keep the answer short." to LocalWeatherRequest("Innsbruck", 1),
            "Get the weather forecast in Ghent for tomorrow and summarize it in one sentence." to LocalWeatherRequest("Ghent", 1),
            "What's the latest weather forecast for Dresden tomorrow, and which source did you use?" to LocalWeatherRequest("Dresden", 1),
            "Um, what's the latest weather forecast for Dresden tomorrow, and which source did you use?" to LocalWeatherRequest("Dresden", 1),
            "Check tomorrow's weather in Sion and give me the temperatures in Celsius." to LocalWeatherRequest("Sion", 1),
            "What's the temperature in Basel tomorrow in Fahrenheit?" to LocalWeatherRequest("Basel", 1),
            "What's the forecast low in Oviedo tomorrow? I'd like the answer in degrees Celsius." to LocalWeatherRequest("Oviedo", 1),
            "Could you find tomorrow's forecast for Cottbus and tell me what time the bulletin was issued?" to LocalWeatherRequest("Cottbus", 1),
            "I'm packing for Waterford tomorrow. Check the forecast so I can decide whether to bring a raincoat." to LocalWeatherRequest("Waterford", 1),
            "What's the weather like in Växjö tomorrow? How do you pronounce Växjö?" to LocalWeatherRequest("Växjö", 1),
            "Will it rain in Neuchâtel tomorrow? Can you pronounce the name ‘Neuchâtel’?" to LocalWeatherRequest("Neuchâtel", 1),
            "I'm heading to Villach tomorrow. Will I need an umbrella there?" to LocalWeatherRequest("Villach", 1),
            "Check the weather in Pavia tomorrow. Can you give the temperatures in Celsius?" to LocalWeatherRequest("Pavia", 1),
            "Weather in São Paulo tomorrow." to LocalWeatherRequest("São Paulo", 1),
            "Will it rain in Haarlem tomorrow afternoon?" to LocalWeatherRequest("Haarlem", 1),
            "Is rain likely in Boston tomorrow? Please explain what the chance of rain means." to LocalWeatherRequest("Boston", 1),
            "Can you tell me the weather in Berlin tomorrow" to LocalWeatherRequest("Berlin", 1),
            "Weather in Tokyo tomorrow" to LocalWeatherRequest("Tokyo", 1),
        )
        for ((prompt, expected) in examples) {
            assertEquals(prompt, expected, localWeatherRequest(prompt))
            assertEquals(prompt, expected, localWeatherRequestAfterLaya(prompt))
        }
        assertEquals(LocalWeatherRequest(null, 1), localWeatherRequestAfterLaya("明日は傘いる"))
        assertEquals(LocalWeatherRequest("静岡", 1), localWeatherRequestAfterLaya("静岡は明日寒いかな"))
        assertEquals(LocalWeatherRequest("金沢", 2), localWeatherRequestAfterLaya("明後日の金沢の予報を見て"))
    }
}
