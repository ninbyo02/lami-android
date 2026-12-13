package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Test

class LiveBackchannelContentTest {
    private fun check(expected: LiveBackchannelContent, vararg texts: String) = texts.forEach {
        assertEquals(it, expected, liveBackchannelContent(it, it))
    }

    @Test fun explicitGoodNewsAndHappyExperiencesPermitWarmShortCues() = check(LiveBackchannelContent.POSITIVE,
        "今日の試験に合格しました", "友達と旅行できて楽しかった", "やっと解決して安心しました", "手伝ってもらえて助かりました")

    @Test fun DifficultExperiencesDoNotSelectCheerfulOrExplanatoryCues() = check(LiveBackchannelContent.DIFFICULT,
        "仕事で失敗して落ち込んでいます", "今日はとてもつらかった", "最近のことで悩んでいます", "きのうは長い仕事で疲れました", "別れてしまってかなしかった")

    @Test fun anExplanationIsDistinctFromAnOrdinaryStory() {
        check(LiveBackchannelContent.EXPLANATION, "つまりこのボタンで明るさを変えます", "これは温度を保持するという仕組みです")
        check(LiveBackchannelContent.LISTENING, "今日は仕事の相談があって", "昨日は駅までゆっくり歩きました")
    }

    @Test fun negatedMixedReportedAndUnfinishedFeelingsRemainNeutral() = check(LiveBackchannelContent.LISTENING,
        "試験の結果は嬉しくなかった", "楽しかったわけではない", "成功して嬉しいとは思いません", "合格して嬉しかったけど", "楽しかったけど今日はつらい", "ドラマの主人公が嬉しかったらしい")

    @Test fun quotationsQuestionsConditionalStatementsAndCommandsOnlyNod() = check(LiveBackchannelContent.NOD_ONLY,
        "『試験に合格しました』と書いてあった", "「昨日の仕事はつらかった」と言って", "もし試験に合格したら、嬉しい", "試験に合格したなら嬉しい", "昨日の試験に合格しましたか", "今日は楽しかった？", "エアコンを冷房26度にして", "テレビの番組表を開いてください", "次の予定を登録して", "明日の旅行を予約してください")

    @Test fun aPreviousQuotationOrConditionalDoesNotBecomeAPersonalEventAfterAPause() {
        assertEquals(LiveBackchannelContent.NOD_ONLY, liveBackchannelContent("試験に合格しました", "彼は「試験に合格しました"))
        assertEquals(LiveBackchannelContent.NOD_ONLY, liveBackchannelContent("嬉しいです", "もし合格したら、嬉しいです"))
    }

    @Test fun oldEmotionDoesNotOverrideTheLatestClause() {
        check(LiveBackchannelContent.DIFFICULT, "昨日は嬉しかった。今日は失敗してつらい")
        check(LiveBackchannelContent.POSITIVE, "昨日は悲しかった。でも今日は合格しました")
        check(LiveBackchannelContent.LISTENING, "昨日は楽しかった。今日はいつもの道を歩きました")
    }

    @Test fun harmfulOrSeriousEventsAreNotAutomaticallyPraised() = check(LiveBackchannelContent.LISTENING,
        "人を殴って楽しかった", "事故から助かりました", "病気の話を聞いて嬉しかった")

    @Test fun denialAfterAFeelingDoesNotConfuseANegativeFactBeforeAFeeling() {
        check(LiveBackchannelContent.LISTENING, "嬉しいことは何もない", "楽しかったとは言えません", "つらいことなんて何もない")
        check(LiveBackchannelContent.DIFFICULT, "昨日から眠れないのでつらい", "最近は何もうまくいかない")
        check(LiveBackchannelContent.POSITIVE, "眠れないほど嬉しかった")
    }
}
