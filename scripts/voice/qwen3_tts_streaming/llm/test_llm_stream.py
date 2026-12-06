#!/usr/bin/env python3
import contextlib
import json
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from llm_stream import Delta, NDJSONParser, OllamaConfig, OllamaStream, PhraseChunker, StreamCancelled, StreamError


def wire(text='', done=False):
    return (json.dumps({'message': {'role': 'assistant', 'content': text}, 'done': done,
                        **({'eval_count': 7, 'load_duration': 1000} if done else {})}, ensure_ascii=False) + '\n').encode()


@contextlib.contextmanager
def fake_ollama(chunks, pause_after=None, status=200):
    state = {'requests': [], 'paused': threading.Event(), 'release': threading.Event()}
    class Handler(BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.1'
        def log_message(self, *args):
            pass
        def do_POST(self):
            state['requests'].append(json.loads(self.rfile.read(int(self.headers.get('Content-Length', 0)))))
            self.send_response(status)
            self.send_header('Content-Type', 'application/x-ndjson')
            self.send_header('Connection', 'close')
            self.end_headers()
            try:
                for index, chunk in enumerate(chunks):
                    self.wfile.write(chunk)
                    self.wfile.flush()
                    if pause_after == index:
                        state['paused'].set()
                        state['release'].wait(2)
            except (BrokenPipeError, ConnectionResetError):
                pass
            self.close_connection = True
    server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield f'http://127.0.0.1:{server.server_port}', state
    finally:
        state['release'].set()
        server.shutdown()
        server.server_close()
        thread.join(timeout=1)


class ParserTests(unittest.TestCase):
    def test_utf8_split_at_every_byte_and_crlf(self):
        expected = [{'message': {'content': 'こんにちは。🌸'}}, {'done': True}]
        raw = ('\r\n' + '\r\n'.join(json.dumps(x, ensure_ascii=False) for x in expected) + '\r\n').encode()
        parser = NDJSONParser()
        got = []
        for byte in raw:
            got += parser.feed(bytes([byte]))
        got += parser.finish()
        self.assertEqual(got, expected)

    def test_last_line_without_newline(self):
        parser = NDJSONParser()
        self.assertEqual(parser.feed(b'{"done":true}'), [])
        self.assertEqual(parser.finish(), [{'done': True}])
        self.assertEqual(parser.finish(), [])
        with self.assertRaises(StreamError):
            parser.feed(b'x')

    def test_incomplete_utf8_rejected(self):
        parser = NDJSONParser()
        parser.feed('あ'.encode()[:2])
        with self.assertRaises(UnicodeDecodeError):
            parser.finish()

    def test_large_or_nonobject_records_rejected(self):
        with self.assertRaises(StreamError):
            NDJSONParser(8).feed(b'123456789')
        with self.assertRaises(StreamError):
            NDJSONParser(8).feed(b'{"a":12345}\n')
        with self.assertRaises(StreamError):
            NDJSONParser().feed(b'[]\n')
        with self.assertRaises(json.JSONDecodeError):
            NDJSONParser().feed(b'{broken}\n')


class PhraseTests(unittest.TestCase):
    def collect(self, parts, **kwargs):
        chunker = PhraseChunker(**kwargs)
        result = []
        for index, part in enumerate(parts):
            result += chunker.feed(Delta(part, 1000 + index, index))
        result += chunker.finish()
        self.assertEqual(chunker.finish(), [])
        return chunker, result

    def test_japanese_every_split_preserves_text(self):
        text = ' 今日は晴れています。午後は公園へ行き、ゆっくり散歩しましょう。最後の句点なし'
        for split in range(len(text) + 1):
            _, phrases = self.collect([text[:split], text[split:]])
            self.assertEqual(''.join(p.text for p in phrases), text)
            self.assertEqual([p.start for p in phrases], [0] + [p.end for p in phrases[:-1]])
            self.assertEqual(phrases[-1].end, len(text))
            self.assertTrue(all(len(p.text) <= 40 for p in phrases))

    def test_more_than_one_early_sentence(self):
        chunker = PhraseChunker()
        one = chunker.feed(Delta('最初の文です。', 10, 0))
        two = chunker.feed(Delta('次の文です。', 20, 1))
        self.assertEqual([p.text for p in one + two], ['最初の文です。', '次の文です。'])
        self.assertEqual([p.received_ns for p in one + two], [10, 20])

    def test_long_unpunctuated_output_is_bounded_and_flushed(self):
        text = 'あ' * 105
        _, phrases = self.collect([text])
        self.assertEqual([len(p.text) for p in phrases], [40, 40, 25])
        self.assertEqual([p.reason for p in phrases], ['max_chars', 'max_chars', 'terminal_tail'])
        self.assertEqual(''.join(p.text for p in phrases), text)

    def test_unicode_is_not_normalized_or_dropped(self):
        text = 'おはよう。か\u3099くせい🌸です。\r\n 末尾 '
        _, phrases = self.collect(list(text))
        self.assertEqual(''.join(p.text for p in phrases), text)

    def test_short_clauses_wait_for_complete_sentence(self):
        c = PhraseChunker()
        self.assertEqual(c.POLICY_VERSION, 'sentence_first_v2')
        self.assertEqual(c.feed(Delta('', 1, 0)), [])
        self.assertEqual(c.feed(Delta('水筒やタオル、', 2, 1)), [])
        self.assertEqual(c.feed(Delta('日焼け止めなど、', 3, 2)), [])
        ending = '必要なものを忘れずに持参してください。'
        p = c.feed(Delta(ending, 4, 3))
        self.assertEqual([x.text for x in p], ['水筒やタオル、日焼け止めなど、' + ending])
        self.assertEqual(p[0].reason, 'sentence')
        self.assertEqual(p[0].received_ns, 4)
        self.assertEqual(c.finish(5), [])
        with self.assertRaises(StreamError):
            c.feed(Delta('続き', 6, 4))

    def test_clause_boundary_needs_target_length(self):
        c = PhraseChunker()
        self.assertEqual(c.feed(Delta('あ' * 22 + '、', 1, 0)), [])
        p = c.feed(Delta('、', 2, 1))
        self.assertEqual([(len(x.text), x.reason) for x in p], [(24, 'clause')])
        self.assertEqual(c.finish(3), [])

    def test_complete_sentence_precedes_long_clause_in_same_delta(self):
        text = 'あ' * 23 + '、続きの文です。'
        c = PhraseChunker()
        p = c.feed(Delta(text, 1, 0))
        self.assertEqual([x.text for x in p], [text])
        self.assertEqual(p[0].reason, 'sentence')

    def test_short_sentence_waits_until_minimum_or_terminal(self):
        c = PhraseChunker()
        self.assertEqual(c.feed(Delta('はい。', 1, 0)), [])
        p = c.feed(Delta('いいえ。', 2, 1))
        self.assertEqual([x.text for x in p], ['はい。いいえ。'])
        self.assertEqual(c.feed(Delta('了解。', 3, 2)), [])
        tail = c.finish(100)
        self.assertEqual([(x.text, x.reason, x.received_ns) for x in tail],
                         [('了解。', 'terminal_tail', 100)])
        self.assertEqual(c.finish(101), [])

    def test_pilot_response_keeps_four_spoken_sentences(self):
        text = ('散歩に備えて、動きやすい服装と靴を選びましょう。\n'
                '水筒やタオル、日焼け止めなど、必要なものを忘れずに持参してください。\n'
                '公園では、自然を楽しみながらゆっくりと歩きましょう。\n'
                '美しい景色や鳥のさえずりを感じて、心身ともにリフレッシュしてください。')
        # Verify actual token-like character arrivals as well as every possible
        # two-record network split; no short comma clause may escape early.
        partitions = [list(text)] + [[text[:i], text[i:]] for i in range(len(text) + 1)]
        for parts in partitions:
            _, phrases = self.collect(parts)
            self.assertEqual(''.join(p.text for p in phrases), text)
            spoken = [p for p in phrases if p.text.strip()]
            self.assertEqual(len(spoken), 4)
            self.assertTrue(all(p.reason == 'sentence' for p in spoken))
            self.assertTrue(all(6 <= len(p.text) <= 40 for p in spoken))

    def test_append_only_repeated_text_is_not_treated_as_revision(self):
        text = '繰り返します。'
        _, phrases = self.collect([text, text])
        self.assertEqual([p.text for p in phrases], [text, text])
        self.assertEqual([(p.start, p.end) for p in phrases],
                         [(0, len(text)), (len(text), len(text) * 2)])


class HttpTests(unittest.TestCase):
    def make(self, url, **options):
        return OllamaStream(OllamaConfig(base_url=url, **options))

    def test_real_http_fragmented_utf8_and_terminal(self):
        raw = wire('こんにちは。') + wire('散歩しましょう。') + wire(done=True)
        chunks = [raw[i:i + 3] for i in range(0, len(raw), 3)]
        with fake_ollama(chunks) as (url, state):
            client = self.make(url)
            events = []
            got = list(client.stream([{'role': 'user', 'content': '挨拶してください'}], on_event=events.append))
            self.assertEqual(''.join(x.text for x in got), 'こんにちは。散歩しましょう。')
            self.assertEqual([x.index for x in got], [0, 1])
            self.assertEqual(client.summary['status'], 'complete')
            self.assertEqual(client.summary['terminal']['eval_count'], 7)
            self.assertEqual(client.summary['thinking_chars'], 0)
            self.assertLessEqual(client.summary['request_ns'], got[0].received_ns)
            self.assertLessEqual(got[-1].received_ns, client.summary['completed_ns'])
            self.assertEqual(events[0]['event'], 'llm_request')
            self.assertEqual(events[-1]['event'], 'llm_terminal')
            self.assertFalse(state['requests'][0]['think'])
            self.assertTrue(state['requests'][0]['stream'])
            self.assertEqual(state['requests'][0]['options']['temperature'], 0.0)

    def test_eof_without_terminal_is_failure(self):
        with fake_ollama([wire('途中です')]) as (url, _):
            client = self.make(url)
            with self.assertRaisesRegex(StreamError, 'without a terminal'):
                list(client.stream([{'role': 'user', 'content': 'test'}]))
            self.assertEqual(client.summary['text'], '途中です')
            self.assertEqual(client.summary['status'], 'failed')

    def test_http_and_embedded_errors(self):
        for status, data in [(500, b'local failure'), (200, b'{"error":"bad model"}\n')]:
            with fake_ollama([data], status=status) as (url, _):
                with self.assertRaises(StreamError):
                    list(self.make(url).stream([{'role': 'user', 'content': 'test'}]))

    def test_cancel_interrupts_blocked_close_delimited_read(self):
        with fake_ollama([wire('最初。'), wire('続き。'), wire(done=True)], pause_after=0) as (url, state):
            client = self.make(url, timeout_seconds=10)
            cancel = threading.Event()
            outcome = []
            def run():
                try:
                    list(client.stream([{'role': 'user', 'content': 'test'}], cancel_event=cancel))
                except Exception as exc:
                    outcome.append(exc)
            thread = threading.Thread(target=run)
            thread.start()
            self.assertTrue(state['paused'].wait(1))
            start = time.monotonic()
            cancel.set()
            thread.join(timeout=0.75)
            self.assertFalse(thread.is_alive(), 'Cancellation failed to unblock HTTP read')
            self.assertLess(time.monotonic() - start, 0.75)
            self.assertIsInstance(outcome[0], StreamCancelled)
            self.assertEqual(client.summary['status'], 'cancelled')

    def test_consumer_closes_without_leaking_active_client(self):
        with fake_ollama([wire('最初。'), wire(done=True)], pause_after=0) as (url, _):
            client = self.make(url)
            stream = client.stream([{'role': 'user', 'content': 'test'}])
            self.assertEqual(next(stream).text, '最初。')
            with self.assertRaisesRegex(StreamError, 'one active'):
                next(client.stream([{'role': 'user', 'content': 'other'}]))
            stream.close()
            self.assertFalse(client._active)
            self.assertEqual(client.summary['status'], 'consumer_closed')

    def test_content_limit_never_silently_truncates(self):
        with fake_ollama([wire('あいうえお'), wire(done=True)]) as (url, _):
            client = self.make(url, max_content_chars=4)
            with self.assertRaisesRegex(StreamError, 'bound'):
                list(client.stream([{'role': 'user', 'content': 'test'}]))
            self.assertEqual(client.summary['status'], 'failed')

    def test_only_local_origin(self):
        for url in ['https://example.org', 'http://192.168.1.2', 'http://127.0.0.1/private', 'http://user:pass@127.0.0.1']:
            with self.assertRaises(ValueError):
                self.make(url)


if __name__ == '__main__':
    unittest.main(verbosity=2)
