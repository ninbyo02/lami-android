"""Host-only algebra replay of the pinned SM8750 Adreno candidate.

The original split() and reconstruct() functions are compiled verbatim. Integer
coefficients are computed on the CPU using the same diagonal sums as the OpenCL
kernel. This is a numerical integration probe, NOT a GPU/NPU performance test or
a device certificate. Host long double precision can differ from Android's.
"""
import ctypes
import hashlib
import json
from pathlib import Path
import re
import subprocess

import numpy as np
import torch


DEFAULT_OZAKI = Path("/home/sato/project/ozaki-accuracy-worktrees/sm8750-verified-20261114")
MAX_PRODUCTS = 1_000_000
MAX_OUTPUTS = 100_000
MAX_INNER = 131_072


def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def build_host_library(ozaki, output):
    output.mkdir(parents=True, exist_ok=True)
    original = ozaki / "benchmark/sm8750_adreno_gemm_candidate.cpp"
    source = original.read_text()
    for pattern in (r"max_slices = 6;", r"slice_bits = 15;", r"max_products = 1'000'000;",
                    r"max_outputs = 100'000;", r"max_inner = 131'072;"):
        if not re.search(pattern, source):
            raise ValueError("The Adreno source contract changed: " + pattern)
    split = source[source.index("struct Slices {"):source.index("struct GpuResult {")]
    reconstruct = source[source.index("std::vector<double> reconstruct("):source.index("void execute(")]
    code = r'''
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <limits>
#include <stdexcept>
#include <vector>
#include <chrono>
using cl_short = std::int16_t;
using cl_long = std::int64_t;
using cl_uint = std::uint32_t;
constexpr cl_uint max_slices = 6;
constexpr int slice_bits = 15;
constexpr std::int64_t digit_max = (1 << slice_bits) - 1;
''' + split + reconstruct + r'''
extern "C" int probe_long_double_digits() { return std::numeric_limits<long double>::digits; }
extern "C" int probe_gemm(const double *ap, const double *bp, double *out,
                          std::size_t m, std::size_t k, std::size_t n,
                          double *stats, char *message, std::size_t message_size) {
    try {
        if (m == 0 || k == 0 || n == 0 || n > 100000 || m > 100000/n ||
            k > 1000000/(m*n) || k > 131072) throw std::runtime_error("shape budget exceeded");
        const std::vector<double> av(ap, ap+m*k), bv(bp, bp+k*n);
        for (auto x : av) if (!std::isfinite(x)) throw std::runtime_error("nonfinite left input");
        for (auto x : bv) if (!std::isfinite(x)) throw std::runtime_error("nonfinite right input");
        using clock = std::chrono::steady_clock;
        const auto t0 = clock::now();
        const auto a = split(av, m, k, true), b = split(bv, k, n, false);
        const auto t1 = clock::now();
        const auto planes = a.planes + b.planes - 1;
        std::vector<cl_long> coefficients(m*n*planes);
        // Same integer expressions and order as gemm_coefficients in the source.
        for (cl_uint d=0; d<planes; ++d) {
            const cl_uint begin = d >= b.planes ? d-b.planes+1 : 0;
            const cl_uint end = std::min(a.planes-1, d);
            for (std::size_t i=0; i<m; ++i) for (std::size_t j=0; j<n; ++j) {
                cl_long sum=0;
                for (cl_uint u=begin; u<=end; ++u) {
                    const auto v=d-u;
                    const auto left=(u*m+i)*k;
                    const auto right=v*k*n+j;
                    for (std::size_t p=0; p<k; ++p)
                        sum += static_cast<cl_long>(a.digits[left+p]) *
                               static_cast<cl_long>(b.digits[right+p*n]);
                }
                coefficients[(d*m+i)*n+j]=sum;
            }
        }
        const auto t2 = clock::now();
        const auto result = reconstruct(coefficients, a, b, m, n);
        std::copy(result.begin(), result.end(), out);
        const auto t3 = clock::now();
        stats[0]=a.planes; stats[1]=b.planes;
        stats[2]=std::chrono::duration<double,std::milli>(t1-t0).count();
        stats[3]=std::chrono::duration<double,std::milli>(t2-t1).count();
        stats[4]=std::chrono::duration<double,std::milli>(t3-t2).count();
        return 0;
    } catch (const std::exception &e) {
        std::snprintf(message, message_size, "%s", e.what()); return 1;
    }
}
'''
    generated = output / "host_candidate.cpp"
    generated.write_text(code)
    library = output / "libhost_candidate.so"
    command = ["g++", "-std=c++20", "-O3", "-fPIC", "-shared", str(generated), "-o", str(library)]
    subprocess.run(command, check=True, capture_output=True)
    manifest = {"source_path": str(original), "source_sha256": digest(original),
                "generated_source_sha256": digest(generated), "library_sha256": digest(library),
                "ozaki_commit": subprocess.check_output(["git", "-C", str(ozaki), "rev-parse", "HEAD"], text=True).strip(),
                "compiler": subprocess.check_output(["g++", "--version"], text=True).splitlines()[0],
                "build_command": command, "scope": "host CPU replay; no accelerator execution"}
    (output / "build.json").write_text(json.dumps(manifest, indent=2) + "\n")
    return library, manifest


class HostCandidate:
    def __init__(self, library):
        self.lib = ctypes.CDLL(str(library.resolve()))
        pointer = np.ctypeslib.ndpointer(dtype=np.float64, flags="C_CONTIGUOUS")
        self.lib.probe_gemm.argtypes = [pointer, pointer, pointer, ctypes.c_size_t,
                                       ctypes.c_size_t, ctypes.c_size_t, pointer, ctypes.c_char_p, ctypes.c_size_t]
        self.lib.probe_gemm.restype = ctypes.c_int
        self.lib.probe_long_double_digits.restype = ctypes.c_int
        self.calls = []
        self.fixtures = {}
        self.numeric_checks = []
        self.forward_mode = "replay"
        self.backward_mode = "replay"

    def tile(self, a, b):
        a, b = np.ascontiguousarray(a, dtype=np.float64), np.ascontiguousarray(b, dtype=np.float64)
        m, k = a.shape
        if b.ndim != 2 or b.shape[0] != k:
            raise ValueError("incompatible matrix dimensions")
        n = b.shape[1]
        out = np.empty((m, n), dtype=np.float64)
        stats = np.zeros(5, dtype=np.float64)
        message = ctypes.create_string_buffer(1024)
        status = self.lib.probe_gemm(a, b, out, m, k, n, stats, message, len(message))
        if status:
            raise ValueError(message.value.decode())
        self.calls.append({"shape": [m, k, n], "planes_a": int(stats[0]), "planes_b": int(stats[1]),
                           "host_split_ms": stats[2], "host_coefficients_ms": stats[3],
                           "host_reconstruct_ms": stats[4]})
        return out

    def matmul(self, left, right, label="matrix"):
        a, b = np.asarray(left, dtype=np.float64), np.asarray(right, dtype=np.float64)
        if a.ndim < 2 or b.ndim < 2 or a.shape[-1] != b.shape[-2]:
            raise ValueError("expected broadcastable rank >=2 matrices")
        m, k, n = a.shape[-2], a.shape[-1], b.shape[-1]
        if min(m, k, n) <= 0 or k > MAX_INNER:
            raise ValueError("unsupported matrix shape")
        batch = np.broadcast_shapes(a.shape[:-2], b.shape[:-2])
        aa = np.broadcast_to(a, (*batch, m, k)).reshape(-1, m, k)
        bb = np.broadcast_to(b, (*batch, k, n)).reshape(-1, k, n)
        output = np.empty((len(aa), m, n), dtype=np.float64)
        tm = min(m, 32, max(1, MAX_PRODUCTS // k))
        tn = min(n, 64, MAX_PRODUCTS // (tm * k), MAX_OUTPUTS // tm)
        for batch_index, (av, bv) in enumerate(zip(aa, bb)):
            for i in range(0, m, tm):
                for j in range(0, n, tn):
                    at, bt = av[i:i+tm], bv[:, j:j+tn]
                    output[batch_index, i:i+tm, j:j+tn] = self.tile(at, bt)
                    if label not in self.fixtures:
                        self.fixtures[label] = (at.copy(), bt.copy())
        return output.reshape(*batch, m, n)


class CandidateConv1x1Function(torch.autograd.Function):
    @staticmethod
    def forward(ctx, x, weight, bias, backend):
        if x.device.type != "cpu" or x.dtype != torch.float32 or weight.requires_grad:
            raise ValueError("probe supports CPU FP32 and frozen weights only")
        ctx.backend = backend
        ctx.save_for_backward(weight)
        reference = torch.nn.functional.conv1d(x, weight, bias)
        if backend.forward_mode == "torch_conv":
            backend.numeric_checks.append({"phase": "forward", "mode": "unchanged_torch_conv",
                                           "input_shape": list(x.shape),
                                           **error_metrics(reference.numpy(), reference.numpy())})
            return reference
        if backend.forward_mode == "torch_matmul":
            value = torch.matmul(x.transpose(1, 2), weight[:, :, 0].t()).transpose(1, 2).contiguous()
            return value if bias is None else value + bias[None, :, None]
        if backend.forward_mode != "replay":
            raise ValueError("unknown forward mode")
        left = x.detach().transpose(1, 2).numpy()
        right = weight.detach()[:, :, 0].t().numpy()
        y = backend.matmul(left, right, "forward").astype(np.float32)
        if not np.isfinite(y).all():
            raise ValueError("candidate output overflowed FP32")
        value = torch.from_numpy(y).transpose(1, 2).contiguous()
        if bias is not None:
            value = value + bias[None, :, None]
        backend.numeric_checks.append({"phase": "forward", "input_shape": list(x.shape),
                                       **error_metrics(value.numpy(), reference.numpy())})
        return value

    @staticmethod
    def backward(ctx, dy):
        (weight,) = ctx.saved_tensors
        if ctx.backend.backward_mode == "torch_conv":
            return torch.nn.functional.conv_transpose1d(dy, weight), None, None, None
        if ctx.backend.backward_mode == "torch_matmul":
            return torch.matmul(dy.transpose(1,2), weight[:, :, 0]).transpose(1,2).contiguous(), None, None, None
        if ctx.backend.backward_mode != "replay":
            raise ValueError("unknown backward mode")
        # Differentiate the original real matrix product, not the digit splitting.
        dx = ctx.backend.matmul(dy.detach().transpose(1, 2).numpy(),
                                weight.detach()[:, :, 0].numpy(), "input_gradient").astype(np.float32)
        if not np.isfinite(dx).all():
            raise ValueError("candidate gradient overflowed FP32")
        value = torch.from_numpy(dx).transpose(1, 2).contiguous()
        reference = torch.nn.functional.conv_transpose1d(dy, weight)
        ctx.backend.numeric_checks.append({"phase": "input_gradient", "input_shape": list(dy.shape),
                                           **error_metrics(value.numpy(), reference.numpy())})
        return value, None, None, None


def candidate_conv_forward(module, x, backend):
    if not isinstance(module, torch.nn.Conv1d) or module.kernel_size != (1,) or module.groups != 1:
        raise ValueError("expected a dense Conv1d with kernel size one")
    if module.stride != (1,) or module.padding != (0,) or module.dilation != (1,):
        raise ValueError("unsupported convolution geometry")
    if module.bias is not None and module.bias.requires_grad:
        raise ValueError("bias must be frozen")
    return CandidateConv1x1Function.apply(x, module.weight, module.bias, backend)


def error_metrics(candidate, reference):
    a, b = np.asarray(candidate, dtype=np.float64).ravel(), np.asarray(reference, dtype=np.float64).ravel()
    difference = a-b
    norm = np.linalg.norm(b)
    cosine = float(np.dot(a, b)/(np.linalg.norm(a)*norm)) if norm and np.linalg.norm(a) else None
    return {"max_absolute": float(np.max(np.abs(difference))),
            "rms": float(np.sqrt(np.mean(difference*difference))),
            "relative_l2": float(np.linalg.norm(difference)/max(norm, np.finfo(float).tiny)),
            "cosine": cosine}


def export_device_requests(backend, output):
    output.mkdir(parents=True, exist_ok=True)
    entries = []
    for label, (a, b) in backend.fixtures.items():
        # A scale-aware absolute contract much tighter than the FP32 error scale.
        scale = float(np.max(np.abs(a))*np.max(np.abs(b))*a.shape[1])
        tolerance = max(scale * 2.**-40, np.finfo(np.float64).tiny)
        request = {"shape": [a.shape[0], a.shape[1], b.shape[1]],
                   "a_bits": a.astype("<f8").ravel().view("<u8").tolist(),
                   "b_bits": b.astype("<f8").ravel().view("<u8").tolist(),
                   "tolerance_bits": int(np.array([tolerance], dtype="<f8").view("<u8")[0])}
        path = output / (label + ".json")
        path.write_text(json.dumps(request, separators=(",", ":")) + "\n")
        entries.append({"label": label, "shape": request["shape"], "absolute_tolerance": tolerance,
                        "request_sha256": digest(path), "file": path.name,
                        "npu_direct_input_supported": bool(np.equal(a, np.trunc(a)).all() and
                                                           np.equal(b, np.trunc(b)).all() and
                                                           np.max(np.abs(a)) <= 15 and np.max(np.abs(b)) <= 15 and
                                                           max(request["shape"]) <= 256)})
    return entries
