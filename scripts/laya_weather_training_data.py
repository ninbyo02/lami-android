from random import Random

def training_rows():
    # Each intent family supplies its own language and city independently of evaluation.
    forecast = {
        "sun": [
            "{day}の{jp}は日差しがありそうですか",
            "{jp}では{day}、空は晴れますか",
            "{day}の{jp}の気象の見通しが知りたい",
            "{jp}の空の様子を{day}について予想して",
            "{jp}に{day}向かいます。天候の見通しを調べてください",
            "{day}の{jp}、空はどんな感じになりそう？",
            "What's the outlook in {en} {when}?",
        ],
        "rain": [
            "{jp}では{day}どのくらい雨が降りそう？",
            "予定を立てたいので{jp}の{day}の雨の確率を見て",
            "{day}の{jp}は雨具が必要そう？",
            "{jp}で{day}お出かけするなら傘を用意した方が良いですか",
            "{day}の{jp}はいちばん雨が強まるのはいつ？",
            "Could you check whether there's any rain in {en} {when}?",
            "Should I pack an umbrella for my visit to {en} {when}?",
        ],
        "temperature": [
            "{day}の{jp}ではどこまで気温が上がりますか",
            "出張なので、{day}の{jp}の冷え込みを事前に調べて",
            "{day}に{jp}へ行くよ。厚手の上着がいるかな",
            "{day}の{jp}の暑さはどうなりそう？",
            "{jp}の{day}の朝と日中の気温の見込みをお願いします",
            "How cold will it be in {en} {when}?",
            "Is {en} going to be warm enough for a light hoodie {when}?",
        ],
        "snow": [
            "{day}の{jp}は雪の予報が出ている？",
            "{jp}の{day}、雪の降る心配はありますか",
            "{day}の朝に{jp}で車を使うけど、雪になりそうですか",
            "Check if the forecast calls for snowfall in {en} {when}.",
        ],
        "activity": [
            "{day}は{jp}で洗濯物を外に出せるかな",
            "{jp}で{day}に散歩をしたい。天気は良さそう？",
            "{day}、{jp}で日傘を持つか悩んでる",
            "窓を開けたいんですが{day}の{jp}は雨が入りそうですか",
            "Could I dry my laundry outside in {en} {when}?",
            "I'm hoping to picnic in {en} {when}. What will the weather be like?",
        ],
    }
    no_forecast = {
        "translate": [
            "『{day}の{jp}は快晴だよ』とフランス語でどう言う？",
            "{day}、{jp}では雨が降りそうですか、を英語で書いて",
            "校正してください。{day}の{jp}は曇るそうです。",
            "{jp}の{day}の降水確率はいくつ？ をポルトガル語へ",
            "Rewrite the phrase 'It might rain in {en} {when}' in a formal style.",
            "How do you say 'stay dry in {en} {when}' in German?",
        ],
        "climate": [
            "{jp}の気候を日本の他の都市と比べるとどう違いますか",
            "{day}のような時間の表現は気象予報でどうやって使うの？",
            "{jp}の天気が変わりやすい理由は何ですか",
            "{jp}に特有な局地風の仕組みを説明してください",
            "A guide to the average yearly rainfall in {en}, please.",
            "Why does it sometimes rain so heavily around {en}?",
        ],
        "historic": [
            "おととしの{jp}の最も低い気温を探して",
            "昔の{jp}で大雨が観測された年月日について知りたい",
            "{jp}、先週の降水データを一覧にして",
            "{jp}で初雪が観測された日は昨年何月何日でしたか",
            "What weather was recorded in {en} three weeks ago?",
            "Look up last year's record rainfall in {en}.",
        ],
        "action": [
            "天気アプリで{jp}をお気に入りの地点に追加して",
            "{jp}の天候を調べられるアプリをインストールして",
            "天気のウィジェットを{jp}に切り替えて",
            "{day}の{jp}の雨予報について友達にメールを作って",
            "{day}の午後に{jp}の天気をチェックする予定を登録して",
            "{day}の{jp}の降水確率の画面をブラウザで開いて",
            "Mute the weather alert for {en}.",
            "Make a calendar entry to check weather in {en} {when}.",
            "Post a story about {en} and the rain on my social account.",
        ],
        "unrelated": [
            "{jp}で雨の日に使える折りたたみ傘を買うなら何が良いですか",
            "触れても滑りにくい傘の持ち手を選びたい",
            "外干し用の洗濯ばさみの選び方を教えて",
            "気温の単位で°Fを℃に換算する式を書いて",
            "雨や雪の多い星を舞台に{jp}の名前が出る物語を作って",
            "{day}の{jp}が舞台の雪だるまの短編を作って",
            "{day}の{jp}のイベントが始まる時間を調べて",
            "今日は何月何日で、今は何時？",
            "Turn off the kitchen light.",
            "What's the latest news about the airport in {en}?",
            "What fabrics are good for coats in wet weather?",
            "How do I fix the clasp on my umbrella?",
        ],
    }
    informal = [
        (1, [
            "雨降る？", "今日は降りそう？", "明日の朝、傘持ってこうか", "今夜、洗濯物を外に干せる？",
            "出かけるけど上着がないと寒いかな", "今日の雨雲の様子はどう？", "午後から雪かな",
            "あさっての外はどれくらい暑いと思う？", "夕方、雨具あった方がいいのかな", "いま外は何度？",
            "What does the sky look like later?", "Will there be snow after lunch?",
            "Could I get by without an umbrella tonight?", "Do I need to bring a jacket?"
        ]),
        (0, [
            "奈良です", "どの地域で作られた傘ですか", "折り畳み傘の留め具を探している", "いい天気だね",
            "明日は晴れるといいね", "雨っていやだね", "冬は上着を着るよね", "今日の年月日を確認して",
            "その雨についてどう思う？", "降水確率の算出方法を知りたい", "晴れのち雨はどっちが先？",
            "Translate 'snow' into Italian.", "It looks like rain.", "What does your umbrella look like?",
        ]),
    ]
    cities = [("釧路","Oslo"),("倉敷","Stockholm"),("水戸","Zurich"),("八戸","Prague"),("岡山","Taipei"),
              ("岐阜","London"),("熊谷","Seville"),("高松","Toulouse"),("松江","Hamburg"),
              ("沼津","Dublin"),("上田","Brussels"),("郡山","Bordeaux"),("富山","Cork")]
    days = [("きょう", "today"), ("明朝", "tomorrow morning"), ("明後日", "the day after tomorrow"),
            ("今晩", "this evening"), ("明日の午後", "tomorrow afternoon"), ("来週", "next week")]
    rng = Random(8451731)
    rows = []
    for wanted, patterns in [(1,forecast),(0,no_forecast)]:
        for family, family_templates in patterns.items():
            for template in family_templates:
                for jp, en in rng.sample(cities, 13):
                    day, when = rng.choice(days)
                    rows.append((wanted,template.format(jp=jp,en=en,day=day,when=when),family))
    for wanted, cases in informal:
        rows.extend((wanted, text, "short") for text in cases)
    rng.shuffle(rows)
    return list(dict.fromkeys(rows))

def additional_training_rows():
    places = ["秋田市", "藤沢市", "さいたま市", "丸亀市", "宇都宮市", "福山市", "小田原市", "立川市"]
    patterns = {
        1: [
            "{city}はこのあと空がどう変わりますか",
            "{city}、今夜の空は晴れるでしょうか",
            "{city}では雨の始まりは午前でしょうか",
            "{city}に洗濯物を出すなら明日とあさってのどちらがよい？",
            "{city}の天気について現時点の見通しを調べて",
            "{city}のきょうの空模様、雨？",
            "{city}、これから何時に傘が要る？",
            "{city}で犬を散歩させるなら曇る夕方まで待った方がいい？",
            "{city}で明日の降水と視界の予想が知りたい",
        ],
        0: [
            "{city}の空が曇って見えるかこの画像で判断して",
            "{city}は雨なのかライブカメラの映像を見て判断してほしい",
            "{city}の玄関のカメラを開いて、雨滴が映っているか見て",
            "{city}のこの屋外映像では雪が降っているか確認して",
            "{city}の写真が雨天に撮影されたように見えますか",
            "{city}にある温度計の表示をカメラで見て読んで",
            "{city}の天気を報じるニュース映像で人が傘を持っているか見て",
            "スマートホームで{city}のベランダセンサーが雨を検知しているか教えて",
            "{city}の屋外用デジタル温度計を探して",
            "雨用カメラのレンズを{city}で修理できる店舗はある？",
            "{city}の天気予報の表示をスクリーンショットに保存して",
        ],
    }
    return [(label, text.format(city=city), "additional") for label, templates in patterns.items()
            for text in templates for city in places]
