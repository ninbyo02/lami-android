"""Host-only distribution tests; no model weights, GPU, Android, or network required."""

from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


class QwenSpeculativeSamplingTests(unittest.TestCase):
    def test_probability_law_and_conditional_trajectories(self):
        compiler = shutil.which("c++") or shutil.which("g++") or shutil.which("clang++")
        self.assertIsNotNone(compiler, "A C++20 compiler is required for the sampler correctness gate")
        source = Path(__file__).resolve().parent / "qwen3_tts_bf16_runner" / "test_speculative_sampling.cpp"
        with tempfile.TemporaryDirectory(prefix="lami-qwen-spec-sampling-") as directory:
            binary = Path(directory) / "sampling-test"
            build = subprocess.run(
                [compiler, "-std=c++20", "-O2", "-Wall", "-Wextra", "-Werror",
                 "-ffp-contract=off", str(source), "-o", str(binary)],
                capture_output=True, text=True, timeout=60,
            )
            self.assertEqual(build.returncode, 0, build.stdout + build.stderr)
            result = subprocess.run([str(binary)], capture_output=True, text=True, timeout=30)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn("400000 empirical trials passed", result.stdout)


if __name__ == "__main__":
    unittest.main()
