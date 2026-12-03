"""Model-free fault checks of the real PCM gate and benchmark orchestration.

Only external adapter/Ollama/measurement boundaries are replaced. No models,
audio-server processes, HTTP requests, GPU operations or device commands run.
"""
from contextlib import ExitStack, redirect_stdout
from dataclasses import dataclass
import hashlib
import io
import json
from pathlib import Path
import sys
import tempfile
import threading
from types import ModuleType, SimpleNamespace
import unittest
from unittest.mock import patch

import numpy as np
import run_pc_concurrent as runner


@dataclass
class Config:
    kind: str = "teacher"


def valid_report():
    return dict(eos_reached=True, codebooks=16, codes=[[0] * 16],
                pcm_samples=1920, pcm_before_eos=True)


class Producer:
    config = Config()

    def __init__(self, action):
        self.action = action
        self.calls = 0

    def generate(self, text, on_pcm, *, cancel_event=None, on_event=None):
        self.calls += 1
        return self.action(on_pcm, cancel_event)


class PcmGateTests(unittest.TestCase):
    def produce(self, update=None, samples=None):
        data = np.zeros(1920, np.float32) if samples is None else samples

        def action(callback, cancel):
            callback(data)
            result = valid_report()
            result.update(update or {})
            return result
        return Producer(action)

    def test_completed_chunks_are_counted_at_actual_callback(self):
        def action(callback, cancel):
            callback(np.zeros(960, np.float32))
            callback(np.ones(960, np.float32) * 0.25)
            return valid_report()
        received = []
        result = runner.CheckedTts(Producer(action)).generate("test", received.append)
        self.assertEqual([len(part) for part in received], [960, 960])
        self.assertEqual(result["independent_callback_samples"], 1920)
        self.assertEqual(result["independent_callback_chunks"], 2)

    def test_false_eos_rejected_even_after_valid_streamed_pcm(self):
        received = []
        with self.assertRaises(ValueError):
            runner.CheckedTts(self.produce({"eos_reached": False})).generate("test", received.append)
        self.assertEqual(sum(len(x) for x in received), 1920)

    def test_report_cannot_invent_undelivered_samples(self):
        with self.assertRaises(ValueError):
            runner.CheckedTts(self.produce({"pcm_samples": 3840})).generate("test", lambda x: None)

    def test_codec_duration_must_match_callback_samples(self):
        with self.assertRaises(ValueError):
            runner.CheckedTts(self.produce({"codes": [[0] * 16, [1] * 16]})).generate("test", lambda x: None)

    def test_fewer_codebooks_rejected(self):
        with self.assertRaises(ValueError):
            runner.CheckedTts(self.produce({"codebooks": 8, "codes": [[0] * 8]})).generate("test", lambda x: None)

    def test_no_pcm_cannot_be_success(self):
        producer = Producer(lambda callback, cancel: valid_report())
        with self.assertRaises(ValueError):
            runner.CheckedTts(producer).generate("test", lambda x: None)

    def test_precancel_does_not_start_model(self):
        cancel = threading.Event()
        cancel.set()
        producer = self.produce()
        with self.assertRaises(InterruptedError):
            runner.CheckedTts(producer).generate("test", lambda x: None, cancel_event=cancel)
        self.assertEqual(producer.calls, 0)

    def test_cancel_after_final_callback_cannot_return_success(self):
        cancel = threading.Event()

        def action(callback, event):
            callback(np.zeros(1920, np.float32))
            event.set()
            return valid_report()
        with self.assertRaises(InterruptedError):
            runner.CheckedTts(Producer(action)).generate("test", lambda x: None, cancel_event=cancel)

    def test_sink_failure_is_not_a_successful_generation(self):
        error = RuntimeError("controlled sink failure")

        def fail(samples):
            raise error
        with self.assertRaises(RuntimeError) as caught:
            runner.CheckedTts(self.produce()).generate("test", fail)
        self.assertIs(caught.exception, error)

    def test_nonfinite_pcm_rejected_before_sink(self):
        for bad in (np.nan, np.inf):
            with self.subTest(value=bad):
                data = np.zeros(1920, np.float32)
                data[100] = bad
                received = []
                with self.assertRaises(ValueError):
                    runner.CheckedTts(self.produce(samples=data)).generate("test", received.append)
                self.assertEqual(received, [])

    def test_finite_excursions_preserved_and_measured(self):
        data = np.zeros(1920, np.float32)
        data[0], data[1] = 1.25, -1.5
        received = []
        result = runner.CheckedTts(self.produce(samples=data)).generate("test", received.append)
        np.testing.assert_array_equal(received[0], data)
        self.assertEqual(result["independent_callback_out_of_range_samples"], 2)
        self.assertEqual(result["independent_callback_peak"], 1.5)


@dataclass
class LlmConfig:
    model: str
    seed: int
    temperature: float
    num_predict: int
    num_ctx: int
    num_thread: int
    num_gpu: int
    keep_alive: str
    timeout_seconds: float


class OrchestrationTests(unittest.TestCase):
    def invoke(self, gpu, resident, close_error=False, phrase_policy="current", tts_backend="standard", tts_priority="normal", startup_policy="fixed", max_tokens=256, keepalive=120):
        temp = tempfile.TemporaryDirectory(prefix="lami-pc-bench-test-")
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        research = root / "research"
        streaming = root / "qwen3_tts_streaming"
        source_dir = research / "pc_stream"
        source_dir.mkdir(parents=True)
        marker = source_dir / "fixture_backend.py"
        marker.write_bytes(b"# provenance fixture; never imported\n")
        for name in ("bench", "llm", "core", "decoder"):
            (streaming / name).mkdir(parents=True)
        config_file = root / "tts.json"
        fixture_file = root / "fixture.json"
        config_file.write_text('{"kind":"teacher"}\n')
        fixture_file.write_text('{"messages":[{"role":"user","content":"bounded fixture"}]}\n')
        output = root / "output"
        state = {"cases": 0, "closed": 0}

        class Model:
            def __init__(self, config):
                self.config = config

            def generate(self, text, on_pcm, **kwargs):
                on_pcm(np.zeros(1920, np.float32))
                return valid_report()

            def close(self):
                state["closed"] += 1
                if close_error:
                    raise RuntimeError("controlled model close failure")

        class GraphModel(Model):
            def __init__(self, config):
                super().__init__(config)
                state["backend_used"] = "original-graph"

        class PriorityModel(GraphModel):
            def __init__(self, config):
                super().__init__(config)
                state["priority_used"] = "high"

        priority_module = ModuleType("priority_stream")
        priority_module.PriorityOriginalGraphTts = PriorityModel
        graph_module = ModuleType("pc_original_graph")
        graph_module.PcOriginalGraphTts = GraphModel

        class Client:
            def __init__(self, config):
                pass

            def inspect(self):
                return {"resident": {"models": resident}}

            def close(self):
                pass

        old = ModuleType("controlled_old_benchmark")
        old.phrase_settings = lambda args: {}
        old.collect_llm = lambda config, messages: {"scope": "controlled model-free fixture"}

        def measured_case(tts, config, fixture, path, args, **kwargs):
            state["cases"] += 1
            self.assertEqual(args.phrase_policy, phrase_policy)
            self.assertFalse(args.pulse_null)
            self.assertFalse(args.pulse_process)
            self.assertEqual(args.startup_ms, 960 if startup_policy == "token-budget" and max_tokens >= 512 else 480)
            self.assertEqual(config.keep_alive, str(keepalive)+"s")
            report = tts.generate("test", lambda samples: None)
            return dict(mode="actual_llm_and_tts", status="passed", source_generation_rtf=0.5,
                        playout=dict(audio_seconds=0.08, first_pcm_ms=10, first_playback_ms=20,
                                     underrun_count=0, underrun_total_ms=0),
                        pulse_null=None, llm_request_active_overlap_with_playback_ms=0,
                        tts=[report], output_dir=str(path))
        old.run_case = measured_case
        llm_module = ModuleType("llm_stream")
        llm_module.OllamaConfig, llm_module.OllamaStream = LlmConfig, Client
        tts_module = ModuleType("pc_streaming_tts")
        tts_module.PcTtsConfig, tts_module.PcStreamingTts = Config, Model
        spec = SimpleNamespace(loader=SimpleNamespace(exec_module=lambda module: None))
        argv = [str(Path(runner.__file__)), "--tts-config", str(config_file),
                "--fixture", str(fixture_file), "--output-dir", str(output),
                "--llm-num-gpu", str(gpu), "--model", "test-model", "--software-only"]
        argv.extend(["--phrase-policy", phrase_policy, "--tts-backend", tts_backend, "--tts-stream-priority", tts_priority])
        argv.extend(["--startup-policy", startup_policy, "--max-tokens", str(max_tokens), "--llm-keep-alive-seconds", str(keepalive)])
        stdout = io.StringIO()
        exception = None
        with ExitStack() as stack:
            stack.enter_context(patch.object(runner, "ROOT", research))
            stack.enter_context(patch.object(runner, "STREAMING", streaming))
            stack.enter_context(patch.object(runner.importlib.util, "spec_from_file_location", return_value=spec))
            stack.enter_context(patch.object(runner.importlib.util, "module_from_spec", return_value=old))
            stack.enter_context(patch.dict(sys.modules, {"llm_stream": llm_module, "pc_streaming_tts": tts_module, "pc_original_graph": graph_module, "priority_stream": priority_module}))
            stack.enter_context(patch.object(sys, "argv", argv))
            stack.enter_context(patch.object(sys, "path", list(sys.path)))
            stack.enter_context(patch.object(runner.platform, "node", return_value="review-host"))
            stack.enter_context(redirect_stdout(stdout))
            try:
                runner.main()
            except Exception as error:
                exception = error
        return SimpleNamespace(output=output, state=state, error=exception,
                               stdout=stdout.getvalue(), marker=marker,
                               fixture=fixture_file, config=config_file)

    def test_long_request_policy_reaches_real_runner_boundary(self):
        outcome = self.invoke(-1, [{"name":"test-model","size_vram":1024}], startup_policy="token-budget", max_tokens=2048, keepalive=600)
        self.assertIsNone(outcome.error)
        manifest = json.loads((outcome.output/"run-manifest.json").read_text())
        self.assertEqual(manifest["startup_policy"]["requested_startup_ms"], 480)
        self.assertEqual(manifest["startup_policy"]["effective_startup_ms"], 960)
        self.assertEqual(manifest["llm_config"]["keep_alive"], "600s")

    def test_unbounded_keepalive_rejected_before_loading(self):
        outcome = self.invoke(0, [], keepalive=0)
        self.assertIsInstance(outcome.error, ValueError)
        self.assertEqual(outcome.state, {"cases":0,"closed":0})
        self.assertFalse(outcome.output.exists())

    def test_high_priority_routes_to_the_tested_graph_wrapper(self):
        outcome = self.invoke(-1, [{"name": "test-model", "size_vram": 1024}],
                              tts_backend="original-graph", tts_priority="high")
        self.assertIsNone(outcome.error)
        self.assertEqual(outcome.state["priority_used"], "high")
        self.assertEqual(outcome.state["closed"], 1)
        manifest = json.loads((outcome.output / "run-manifest.json").read_text())
        self.assertEqual(manifest["args"]["tts_stream_priority"], "high")

    def test_high_priority_cannot_silently_select_a_standard_voice(self):
        outcome = self.invoke(0, [], tts_priority="high")
        self.assertIsInstance(outcome.error, ValueError)
        self.assertEqual(outcome.state, {"cases": 0, "closed": 0})
        self.assertFalse(outcome.output.exists())

    def test_original_graph_backend_routes_and_records_actual_factory(self):
        outcome = self.invoke(-1, [{"name": "test-model", "size_vram": 1024}],
                              tts_backend="original-graph", phrase_policy="natural")
        self.assertIsNone(outcome.error)
        self.assertEqual(outcome.state, {"cases": 1, "closed": 1, "backend_used": "original-graph"})
        manifest = json.loads((outcome.output / "run-manifest.json").read_text())
        self.assertEqual(manifest["args"]["tts_backend"], "original-graph")
        self.assertEqual(manifest["args"]["phrase_policy"], "natural")

    def test_natural_policy_is_forwarded_by_public_pc_runner(self):
        outcome = self.invoke(0, [{"name": "test-model", "size_vram": 0}],
                              phrase_policy="natural")
        self.assertIsNone(outcome.error)
        manifest = json.loads((outcome.output / "run-manifest.json").read_text())
        self.assertEqual(manifest["args"]["phrase_policy"], "natural")

    def test_wrong_cpu_or_gpu_residency_prevents_measurement(self):
        for requested, vram in ((0, 1024), (-1, 0)):
            with self.subTest(requested=requested, vram=vram):
                outcome = self.invoke(requested, [{"name": "test-model", "size_vram": vram}])
                self.assertIsInstance(outcome.error, ValueError)
                self.assertEqual(outcome.state, {"cases": 0, "closed": 1})
                self.assertEqual(json.loads((outcome.output / "run-manifest.json").read_text())["status"], "failed")
                self.assertFalse((outcome.output / "summary.json").exists())

    def test_missing_selected_model_prevents_measurement(self):
        outcome = self.invoke(0, [{"name": "different-model", "size_vram": 0}])
        self.assertIsInstance(outcome.error, ValueError)
        self.assertEqual(outcome.state["cases"], 0)

    def test_success_records_source_identity_host_and_limited_scope(self):
        outcome = self.invoke(0, [{"name": "test-model", "size_vram": 0}])
        self.assertIsNone(outcome.error)
        self.assertEqual(outcome.state, {"cases": 1, "closed": 1})
        manifest = json.loads((outcome.output / "run-manifest.json").read_text())
        self.assertEqual(manifest["status"], "passed")
        self.assertEqual(manifest["host"], "review-host")
        self.assertEqual(manifest["source_sha256"][str(outcome.marker)],
                         hashlib.sha256(outcome.marker.read_bytes()).hexdigest())
        self.assertEqual(manifest["fixture_sha256"], hashlib.sha256(outcome.fixture.read_bytes()).hexdigest())
        self.assertIn("before measured requests", manifest["llm_placement_observation"])
        summary = json.loads((outcome.output / "summary.json").read_text())
        self.assertTrue(summary["passed"])
        self.assertIn("separate assessments", summary["scope"])

    def test_close_failure_cannot_publish_passed_summary(self):
        outcome = self.invoke(0, [{"name": "test-model", "size_vram": 0}], close_error=True)
        self.assertIsInstance(outcome.error, RuntimeError)
        self.assertEqual(outcome.state, {"cases": 1, "closed": 1})
        manifest = json.loads((outcome.output / "run-manifest.json").read_text())
        summary = json.loads((outcome.output / "summary.json").read_text())
        self.assertEqual(manifest["status"], "failed_cleanup")
        self.assertFalse(summary["passed"])
        self.assertNotIn('"passed": true', outcome.stdout)


if __name__ == "__main__":
    unittest.main()
