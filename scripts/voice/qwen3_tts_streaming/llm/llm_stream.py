#!/usr/bin/env python3
"""Local Ollama NDJSON deltas and bounded, lossless plain-text speech phrases.

No model server is started/stopped here. Timings are client receive timestamps,
not invented model token timestamps. Inference runs only when stream() is consumed.
"""
from __future__ import annotations

import codecs
from dataclasses import asdict, dataclass
import http.client
import ipaddress
import json
import socket
import threading
import time
from typing import Callable, Iterator
from urllib.parse import urlsplit


class StreamError(RuntimeError):
    pass


class StreamCancelled(StreamError):
    pass


class NDJSONParser:
    def __init__(self, max_record_chars: int = 262144):
        self.decoder = codecs.getincrementaldecoder('utf-8')('strict')
        self.pending = ''
        self.max_record_chars = max_record_chars
        self.finished = False

    def _records(self, text: str, final: bool = False) -> list[dict]:
        self.pending += text
        records = []
        while '\n' in self.pending:
            line, self.pending = self.pending.split('\n', 1)
            if len(line) > self.max_record_chars:
                raise StreamError('Ollama NDJSON record exceeds limit')
            if line.strip():
                value = json.loads(line)
                if not isinstance(value, dict):
                    raise StreamError('Ollama record must be a JSON object')
                records.append(value)
        if len(self.pending) > self.max_record_chars:
            raise StreamError('Ollama NDJSON record exceeds limit')
        if final and self.pending.strip():
            value = json.loads(self.pending)
            if not isinstance(value, dict):
                raise StreamError('Ollama record must be a JSON object')
            records.append(value)
        if final:
            self.pending = ''
        return records

    def feed(self, data: bytes) -> list[dict]:
        if self.finished:
            raise StreamError('NDJSON parser already finished')
        return self._records(self.decoder.decode(data))

    def finish(self) -> list[dict]:
        if self.finished:
            return []
        self.finished = True
        return self._records(self.decoder.decode(b'', final=True), final=True)


@dataclass(frozen=True)
class OllamaConfig:
    model: str = 'gemma3:4b'
    base_url: str = 'http://127.0.0.1:11434'
    seed: int = 42
    temperature: float = 0.0
    num_predict: int = 128
    num_ctx: int = 4096
    num_thread: int = 2
    num_gpu: int = -1
    keep_alive: str = '5m'
    timeout_seconds: float = 90.0
    max_content_chars: int = 8192


@dataclass(frozen=True)
class Delta:
    text: str
    received_ns: int
    index: int


@dataclass(frozen=True)
class Phrase:
    text: str
    start: int
    end: int
    received_ns: int
    reason: str


class PhraseChunker:
    """Preserve every Unicode character; bounded chunks for plain Japanese speech.

    Prefer a complete sentence of at least min_chars within max_chars. Clauses
    and spaces may split only from target_chars, avoiding tiny comma fragments.
    An uninterrupted long string splits at max_chars; this can split a Japanese
    word, so the forced bound is explicit in each reason field.
    It is not a Markdown parser or a rewriting/cumulative-text adapter.
    """
    POLICY_VERSION = 'sentence_first_v2'
    STRONG = frozenset('。！？!?\n')
    CLAUSE = frozenset('、,，;；:：')

    def __init__(self, min_chars: int = 6, target_chars: int = 24, max_chars: int = 40):
        if not 1 <= min_chars <= target_chars <= max_chars:
            raise ValueError('Require 1 <= min <= target <= max')
        self.min_chars, self.target_chars, self.max_chars = min_chars, target_chars, max_chars
        self.pending = ''
        self.offset = 0
        self.last_received_ns = 0
        self.finished = False

    def _boundary(self):
        window = self.pending[:self.max_chars]
        # Check the whole available window first: an earlier comma must not
        # split a complete sentence delivered in the same network delta.
        for i, char in enumerate(window):
            if char in self.STRONG and i + 1 >= self.min_chars:
                return i + 1, 'sentence'
        # min_chars is a lower bound for full sentences, not a clause trigger.
        # Waiting for target_chars avoids a fresh TTS prefill after every comma.
        for i, char in enumerate(window):
            if char in self.CLAUSE and i + 1 >= self.target_chars:
                return i + 1, 'clause'
        for i in range(len(window) - 1, self.target_chars - 2, -1):
            if window[i].isspace():
                return i + 1, 'whitespace'
        if len(self.pending) >= self.max_chars:
            return self.max_chars, 'max_chars'
        return None

    def feed(self, delta: Delta) -> list[Phrase]:
        if self.finished:
            raise StreamError('Phrase chunker already finished')
        if not isinstance(delta.text, str):
            raise TypeError('Delta text must be Unicode')
        self.last_received_ns = delta.received_ns
        self.pending += delta.text
        result = []
        while (boundary := self._boundary()) is not None:
            length, reason = boundary
            text, self.pending = self.pending[:length], self.pending[length:]
            result.append(Phrase(text, self.offset, self.offset + length, delta.received_ns, reason))
            self.offset += length
        return result

    def finish(self, received_ns: int | None = None) -> list[Phrase]:
        if self.finished:
            return []
        self.finished = True
        if not self.pending:
            return []
        stamp = self.last_received_ns if received_ns is None else received_ns
        phrase = Phrase(self.pending, self.offset, self.offset + len(self.pending), stamp, 'terminal_tail')
        self.offset = phrase.end
        self.pending = ''
        return [phrase]



class NaturalPhraseChunker(PhraseChunker):
    """Opt-in sentence context with bounded, lossless punctuation fallback.

    Sentence endings flush as soon as available (subject to min_chars), with
    already buffered terminal marks and closing brackets attached up to the hard
    bound. Commas do not trigger early emission. At max_chars, use the latest
    available clause or space even when it precedes target_chars. target_chars
    remains an accepted compatibility setting but is not an early trigger here.

    This is a character bound, not a wall-clock deadline: a stalled LLM may
    require waiting for more text. Closing marks arriving in later deltas and
    future tiny tails cannot be anticipated without lookahead. No punctuation
    rewriting, sentence grouping, or cross-phrase TTS conditioning is performed.
    """
    POLICY_VERSION = 'natural_sentence_v1'
    CLOSING = frozenset('」』）)]】〉》〕｝}”’')

    def _boundary(self):
        window = self.pending[:self.max_chars]
        for i, char in enumerate(window):
            if char in self.STRONG and i + 1 >= self.min_chars:
                end = i + 1
                while end < len(window) and window[end] in self.STRONG | self.CLOSING:
                    end += 1
                return end, 'sentence'
        if len(self.pending) < self.max_chars:
            return None
        for i in range(len(window) - 1, self.min_chars - 2, -1):
            if window[i] in self.CLAUSE:
                return i + 1, 'clause'
            if window[i].isspace():
                return i + 1, 'whitespace'
        return self.max_chars, 'max_chars'

class OllamaStream:
    def __init__(self, config: OllamaConfig = OllamaConfig()):
        address = urlsplit(config.base_url)
        if address.scheme != 'http' or address.path not in ('', '/') or address.query or address.fragment:
            raise ValueError('Use a plain local HTTP origin')
        if address.username or address.password or not address.hostname:
            raise ValueError('Credentials are not accepted by this local adapter')
        host = address.hostname
        if host != 'localhost':
            try:
                if not ipaddress.ip_address(host).is_loopback:
                    raise ValueError('Only loopback inference servers are supported')
            except ValueError as exc:
                raise ValueError('Only loopback inference servers are supported') from exc
        if not config.model or config.num_predict <= 0 or config.num_ctx <= 0 or config.num_thread <= 0:
            raise ValueError('Invalid local model configuration')
        if config.timeout_seconds <= 0 or config.max_content_chars <= 0:
            raise ValueError('Invalid request bounds')
        self.config = config
        self.host, self.port = host, address.port or 80
        self._lock = threading.Lock()
        self._connection = None
        self._socket = None
        self._active = False
        self._closed = threading.Event()
        self.summary = None

    def close(self):
        """Abort only this client's request; never terminate/unload shared servers."""
        self._closed.set()
        with self._lock:
            connection = self._connection
            active_socket = self._socket or (connection.sock if connection is not None else None)
        if connection is not None:
            # shutdown wakes a read in another thread; close alone can leave a
            # buffered HTTPResponse holding the socket alive until its next read.
            if active_socket is not None:
                try:
                    active_socket.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
            connection.close()

    def inspect(self) -> dict:
        """Read-only selected-model metadata; does not load or run a model."""
        result = {}
        for route, key in [('/api/version', 'version'), ('/api/tags', 'installed'), ('/api/ps', 'resident')]:
            conn = http.client.HTTPConnection(self.host, self.port, timeout=5)
            try:
                conn.request('GET', route)
                response = conn.getresponse()
                if response.status != 200:
                    raise StreamError(f'Metadata HTTP {response.status}')
                body = response.read(2_000_001)
                if len(body) > 2_000_000:
                    raise StreamError('Metadata response exceeds limit')
                data = json.loads(body)
                if key == 'installed':
                    data = [m for m in data.get('models', []) if m.get('name') == self.config.model]
                result[key] = data
            finally:
                conn.close()
        return result

    def stream(self, messages: list[dict], cancel_event: threading.Event | None = None,
               on_event: Callable[[dict], None] | None = None) -> Iterator[Delta]:
        with self._lock:
            if self._active:
                raise StreamError('An OllamaStream supports one active request')
            if self._closed.is_set():
                raise StreamCancelled('Client has been closed')
            self._active = True
        config = self.config
        done = threading.Event()
        request_ns = time.monotonic_ns()
        summary = {'config': asdict(config), 'request_ns': request_ns, 'first_token_ns': None,
                   'last_token_ns': None, 'completed_ns': None, 'text': '', 'delta_count': 0,
                   'thinking_chars': 0, 'terminal': None, 'status': 'running'}
        self.summary = summary
        conn = http.client.HTTPConnection(self.host, self.port, timeout=config.timeout_seconds)
        with self._lock:
            self._connection = conn
        def cancelled():
            return self._closed.is_set() or (cancel_event is not None and cancel_event.is_set())
        def watch_cancel():
            while not done.wait(0.025):
                if cancel_event is not None and cancel_event.is_set():
                    self.close()
                    break
        watcher = threading.Thread(target=watch_cancel, daemon=True, name='ollama-cancel')
        watcher.start()
        response = None
        def event(kind: str, stamp: int, **data):
            if on_event:
                on_event({'event': kind, 'time_ns': stamp, **data})
        def accept(record: dict, stamp: int):
            if record.get('error'):
                raise StreamError(str(record['error']))
            message = record.get('message', {})
            if not isinstance(message, dict):
                raise StreamError('Invalid Ollama message')
            text, thinking = message.get('content', ''), message.get('thinking', '')
            if not isinstance(text, str) or not isinstance(thinking, str):
                raise StreamError('Invalid Ollama content')
            summary['thinking_chars'] += len(thinking)
            delta = None
            if text:
                if len(summary['text']) + len(text) > config.max_content_chars:
                    raise StreamError('Generated content exceeds configured bound')
                index = summary['delta_count']
                summary['delta_count'] += 1
                summary['text'] += text
                summary['first_token_ns'] = summary['first_token_ns'] or stamp
                summary['last_token_ns'] = stamp
                event('llm_delta', stamp, index=index, text=text)
                delta = Delta(text, stamp, index)
            if record.get('done') is True:
                summary['completed_ns'] = stamp
                summary['terminal'] = {k: v for k, v in record.items() if k != 'message'}
            return delta
        try:
            if cancelled():
                raise StreamCancelled('Cancelled before request')
            event('llm_request', request_ns, model=config.model)
            payload = {'model': config.model, 'messages': messages, 'stream': True, 'think': False,
                       'keep_alive': config.keep_alive,
                       'options': {'seed': config.seed, 'temperature': config.temperature,
                                   'num_predict': config.num_predict, 'num_ctx': config.num_ctx,
                                   'num_thread': config.num_thread, 'num_gpu': config.num_gpu}}
            conn.request('POST', '/api/chat', body=json.dumps(payload, ensure_ascii=False).encode('utf-8'),
                         headers={'Content-Type': 'application/json', 'Accept': 'application/x-ndjson'})
            with self._lock:
                self._socket = conn.sock
            response = conn.getresponse()
            if response.status != 200:
                raise StreamError(f'Ollama HTTP {response.status}: {response.read(4096).decode(errors="replace")}')
            parser = NDJSONParser()
            while summary['terminal'] is None:
                if cancelled():
                    raise StreamCancelled('Cancelled during generation')
                data = response.read1(4096)
                stamp = time.monotonic_ns()
                records = parser.feed(data) if data else parser.finish()
                for record in records:
                    if summary['terminal'] is not None:
                        raise StreamError('Content follows terminal Ollama record')
                    delta = accept(record, stamp)
                    if delta is not None:
                        yield delta
                if not data:
                    break
            if cancelled():
                raise StreamCancelled('Cancelled during generation')
            if summary['terminal'] is None:
                raise StreamError('Ollama stream ended without a terminal record')
            summary['status'] = 'complete'
            event('llm_terminal', summary['completed_ns'], delta_count=summary['delta_count'],
                  thinking_chars=summary['thinking_chars'])
        except GeneratorExit:
            summary['status'] = 'consumer_closed'
            raise
        except Exception as exc:
            summary['status'] = 'cancelled' if cancelled() or isinstance(exc, StreamCancelled) else 'failed'
            summary['error'] = f'{type(exc).__name__}: {exc}'
            if cancelled() and not isinstance(exc, StreamCancelled):
                raise StreamCancelled('Cancelled during generation') from exc
            raise
        finally:
            done.set()
            if response is not None:
                response.close()
            conn.close()
            watcher.join(timeout=0.2)
            with self._lock:
                self._connection = None
                self._socket = None
                self._active = False
            summary['client_finished_ns'] = time.monotonic_ns()
