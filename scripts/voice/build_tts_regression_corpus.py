#!/usr/bin/env python3
"""Build the finite Japanese TTS regression corpus shared by JVM and device tests."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "app/src/androidTest/assets/tts"
TERMS = [
    ("history", "歴史", "れきし", "レキシ", "日本の歴史についてお話しします。"),
    ("science", "科学", "かがく", "", "身近な科学について調べます。"),
    ("gladly", "喜んで", "よろこんで", "", "はい、喜んでお手伝いします。"),
    ("movie", "映画", "えいが", "", "映画の話をしましょう。"),
    ("music", "音楽", "おんがく", "", "音楽を楽しみましょう。"),
    ("summary", "要約", "ようやく", "ヨーヤク|よーやく", "この文章を要約します。"),
    ("search", "情報検索", "じょうほうけんさく", "", "情報検索をお手伝いします。"),
    ("writing", "文章の作成", "ぶんしょうのさくせい", "", "文章の作成をお手伝いします。"),
    ("knowledge", "知識", "ちしき", "", "知識の確認をお手伝いします。"),
    ("mail", "メール", "めえる", "めーる", "メールの作成をお手伝いします。"),
    ("planning", "企画", "きかく", "", "企画のご相談をお手伝いします。"),
    ("destination", "旅行先", "りょこうさき", "リョコウサキ|りょこーさき", "旅行先のご相談をお手伝いします。"),
    ("story", "短い物語", "みじかいものがたり", "短いものがたり", "短い物語の作成をお手伝いします。"),
    ("fact", "事実", "じじつ", "", "事実を確認します。"),
    ("companion", "雑談相手", "ざつだんあいて", "ザツダンアイテ", "雑談相手になれます。"),
    ("gloom", "憂鬱", "ゆううつ", "ユーウツ|ユウウツ|ユウうつ", "少し憂鬱な気分です。"),
    ("polite-conditional", "よろしければ", "よろしければ", "宜しければ|ヨロシケレバ", "もしよろしければ、ご希望を教えてください。"),
    ("depiction", "描写", "びょうしゃ", "ビョウシャ|びょーしゃ", "風景の描写をお手伝いします。"),
    ("adachi", "足立区", "あだちく", "", "足立区の予定を確認します。"),
    ("seventeenth", "17日", "じゅうしちにち", "１７日", "予定は17日です。"),
    ("zero-minute", "00分", "ぜろふん", "００分|0分|０分", "残りは00分です。"),
]


def escaped(text):
    return text.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")


def write(name, header, rows):
    (OUT / name).write_text("\t".join(header) + "\n" + "".join(
        "\t".join(escaped(str(value)) for value in row) + "\n" for row in rows), encoding="utf-8")


def pair_sequence(size):
    # Eulerian circuit of the complete directed graph, including self-edges.
    remaining = [list(reversed(range(size))) for _ in range(size)]
    stack, circuit = [0], []
    while stack:
        vertex = stack[-1]
        if remaining[vertex]:
            stack.append(remaining[vertex].pop())
        else:
            circuit.append(stack.pop())
    sequence = list(reversed(circuit))
    assert len(sequence) == size * size + 1
    assert len(set(zip(sequence, sequence[1:]))) == size * size
    return sequence


def main():
    OUT.mkdir(parents=True, exist_ok=True)
    write("terms.tsv", ["id", "surface", "reading", "aliases", "context"], TERMS)
    cases = []
    for key, word, reading, _, context in TERMS:
        styles = {
            "bare": word,
            "period": word + "。",
            "parentheses": "（" + word + "）",
            "ascii-parentheses": "(" + word + ")",
            "sentence": context,
            "commas": "対象は、" + word + "、以上です。",
            "example": "（例：" + word + "、ほかの話など）",
            "markdown": "項目はこちらです。\n\n* **" + word + "**\n\n以上です。",
        }
        for style, text in styles.items():
            cases.append((key + "-" + style, key, style, word, reading, text))
    replies = {
        "greeting": "こんにちは。何かお手伝いできることはありますか？",
        "information-search": "こんにちは！😊 今日はいかがお過ごしですか？\n\n何かお手伝いできることはありますか？例えば…\n\n* **調べ物**（情報検索、定義の説明など）\n* **文章作成**（メール、ブログ記事、アイデア出しなど）\n* **翻訳**\n* **雑談相手**\n* **学習のお手伝い**（語学練習、知識の確認など）\n\nどうぞ、お気軽にご要望を教えてくださいね！✨",
        "summary": "こんにちは！今日はどのようなご用件でしょうか？😊\n\n* **何か知りたいこと**はありますか？（例：歴史、科学、最新ニュースなど）\n* **手伝ってほしい作業**はありますか？（例：文章の作成、要約、翻訳、アイデア出しなど）\n* **話したいこと**はありますか？（雑談、気分転換など）\n\nお気軽にご相談ください！✨",
        "travel-story": "はい、喜んでお手伝いします。\n\nご相談はありますか？（例：旅行先、短い物語）\n旅行先のご相談、短い物語の作成をお手伝いします。\n知識、メール、企画、文章の作成、要約、情報検索にも対応します。\n\n項目は、旅行先、短い物語。",
        "fact": "* **質問に答える** (事実、知識など)\n\n事実。\n（事実）\n(事実)\n\n事実を確認します。\nこれは事実です。\n事実上の変更はありません。\n\n確認は以上です。",
        "polite-depiction": "もしよろしければ、風景の描写や人物の描写をお手伝いします。\n\n詳しい説明や、設定に基づいた情報補完もできます。\nご希望を教えてください。",
    }
    cases.extend(("reply-" + key, "", "reply", "", "", text) for key, text in replies.items())
    write("cases.tsv", ["id", "term", "style", "target", "reading", "text"], cases)
    sequence = pair_sequence(len(TERMS))
    # A paragraph still has a known intentional pause; the word order covers every pair.
    blocks = ["、".join(TERMS[index][1] for index in sequence[start:start + 26])
              for start in range(0, len(sequence), 26)]
    text = "\n\n".join(blocks) + "。"
    write("stress.tsv", ["id", "text"], [("all-ordered-pairs", text), ("greeting", replies["greeting"])])
    print(f"{len(TERMS)} terms; {len(cases)} source cases; {len(sequence) - 1} ordered transitions")


if __name__ == "__main__":
    main()
