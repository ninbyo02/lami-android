"""Lossless streaming-boundary tests for the opt-in natural prosody policy."""
import unittest
from llm_stream import Delta, NaturalPhraseChunker, PhraseChunker, StreamError

OBSERVED = '\nさらに、動きやすい服装を選び、タオルやウェットティッシュも用意しておくと便利です。'

def collect(parts, **settings):
    chunker = NaturalPhraseChunker(**settings)
    result = []
    for i, part in enumerate(parts):
        result.extend(chunker.feed(Delta(part, 100 + i, i)))
    result.extend(chunker.finish(999))
    assert chunker.finish(1000) == []
    return result

def partitions(text):
    return [[text], list(text)] + [[text[:i], text[i:]] for i in range(len(text)+1)]

class NaturalPhraseTests(unittest.TestCase):
    def test_observed_suffix_is_kept_in_whole_sentence_at_64(self):
        for parts in partitions(OBSERVED):
            got = collect(parts, max_chars=64)
            self.assertEqual([(p.text, p.reason) for p in got], [(OBSERVED, 'sentence')])
        current = PhraseChunker()
        old = current.feed(Delta(OBSERVED, 1, 0)) + current.finish()
        self.assertEqual(old[-1].text, 'す。')

    def test_comma_does_not_emit_before_hard_bound(self):
        c = NaturalPhraseChunker(max_chars=64)
        prefix = 'あ'*23+'、'
        self.assertEqual(c.feed(Delta(prefix, 1, 0)), [])
        result = c.feed(Delta('続きを自然に話します。', 2, 1))
        self.assertEqual([p.text for p in result], [prefix+'続きを自然に話します。'])
        self.assertEqual(result[0].received_ns, 2)

    def test_at_hard_bound_uses_latest_clause_even_before_target(self):
        cases = [('あ'*15+'、'+'い'*48, 16, 'clause'),
                 ('あ'*15+'、'+'い'*15+'、'+'う'*32, 32, 'clause'),
                 ('a'*10+' '+'b'*53, 11, 'whitespace')]
        for text, length, reason in cases:
            for parts in partitions(text):
                got = collect(parts, max_chars=64)
                self.assertEqual((len(got[0].text), got[0].reason), (length, reason))
                self.assertEqual(''.join(p.text for p in got), text)

    def test_sentence_is_immediate_without_grouping_or_future_wait(self):
        c = NaturalPhraseChunker(max_chars=64)
        got = c.feed(Delta('準備ができたよ。次の文を話すよ。', 10, 0))
        self.assertEqual([p.text for p in got], ['準備ができたよ。','次の文を話すよ。'])
        self.assertTrue(all(p.received_ns == 10 for p in got))
        c = NaturalPhraseChunker(max_chars=64)
        self.assertEqual(c.feed(Delta('準備ができたよ。', 20, 0))[0].received_ns, 20)

    def test_only_already_buffered_closing_marks_are_attached(self):
        text = '「今日はいい天気ですね！？」次の文を話します。'
        got = collect([text], max_chars=64)
        self.assertEqual(got[0].text, '「今日はいい天気ですね！？」')
        self.assertEqual(''.join(p.text for p in got), text)
        # Immediate flush cannot anticipate a closer in the next network delta.
        got = collect(['「今日はいい天気ですね。', '」'], max_chars=64)
        self.assertEqual(got[-1].text, '」')
        self.assertEqual(''.join(p.text for p in got), '「今日はいい天気ですね。」')

    def test_short_control_and_minimum_remain_unchanged(self):
        text = '準備ができたよ。'
        for parts in partitions(text):
            current = PhraseChunker(); expected=[]
            for i, part in enumerate(parts):
                expected += current.feed(Delta(part, 100+i, i))
            expected += current.finish(999)
            self.assertEqual(collect(parts), expected)
        self.assertEqual([p.text for p in collect(['はい。'], max_chars=64)], ['はい。'])

    def test_unicode_conservation_bounds_and_lifecycle_at_every_split(self):
        texts = ['', OBSERVED, 'あ'*145, 'か\u3099くせい🌸です。\r\n「次の文です。」 末尾 ',
                 '「あ'*40+'。'+'」'*3, 'あ'*63+'。'+'」', '短い節、次の節、さらに続く内容を保持します。']
        for text in texts:
            for parts in partitions(text):
                got = collect(parts, max_chars=64)
                self.assertEqual(''.join(p.text for p in got), text)
                self.assertTrue(all(0 < len(p.text) <=64 for p in got))
                if got:
                    self.assertEqual([p.start for p in got], [0]+[p.end for p in got[:-1]])
                    self.assertEqual(got[-1].end, len(text))
        c=NaturalPhraseChunker(max_chars=64);c.finish()
        with self.assertRaises(StreamError): c.feed(Delta('追加',1,0))

if __name__ == '__main__':
    unittest.main()
