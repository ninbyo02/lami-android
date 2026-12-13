#!/usr/bin/env python3
"""Independent exact-rational and gradient checks for the host replay."""
import argparse
from fractions import Fraction
import json
from pathlib import Path

import numpy as np
import torch

from host_backend import DEFAULT_OZAKI, HostCandidate, build_host_library, candidate_conv_forward, error_metrics


def exact_error(a, b, c):
    maximum = Fraction(0)
    for i in range(a.shape[0]):
        for j in range(b.shape[1]):
            expected = sum((Fraction.from_float(float(a[i,k])) * Fraction.from_float(float(b[k,j]))
                            for k in range(a.shape[1])), Fraction(0))
            maximum = max(maximum, abs(expected - Fraction.from_float(float(c[i,j]))))
    return maximum


def run_checks(backend):
    rng = np.random.default_rng(42)
    checks = []
    for label, a, b in [
        ("signed_integer", rng.integers(-15, 16, (5, 11)), rng.integers(-15,16,(11,4))),
        ("fp32_normal", rng.normal(size=(4, 17)).astype(np.float32), rng.normal(size=(17, 6)).astype(np.float32)),
        ("fp32_small_gradient", rng.normal(size=(3, 13)).astype(np.float32)*np.float32(1e-7),
         rng.normal(size=(13,5)).astype(np.float32)),
        ("cancellation", np.array([[1.,1.,1.,1.]],np.float32), np.array([[1e4],[1e-4],[-1e4],[-1e-4]],np.float32)),
    ]:
        a, b = np.asarray(a,dtype=np.float64), np.asarray(b,dtype=np.float64)
        c = backend.tile(a,b)
        error = exact_error(a,b,c)
        # All sampled FP32 products have a scale-aware <=2^-40 absolute bound.
        limit = max(float(np.max(abs(a))*np.max(abs(b))*a.shape[1])*2.**-40, np.finfo(float).tiny)
        assert error <= Fraction.from_float(limit), (label, error, limit)
        checks.append({"name":label,"exact_max_error_fraction":str(error),"absolute_limit":limit,"passed":True})

    # A narrow exponent window deliberately loses the tiny second entry.
    # This must be detected; the host replay itself is not a certifying API.
    a,b=np.array([[1.,2.**-100]]),np.array([[0.],[1.]])
    error=exact_error(a,b,backend.tile(a,b))
    assert error > 0
    checks.append({"name":"wide_exponent_zero_tolerance_rejected_by_exact_oracle",
                   "exact_max_error_fraction":str(error),"passed":True})
    for label,a,b in [
        ("nan_rejected",np.array([[np.nan]]),np.array([[1.]])),
        ("infinite_rejected",np.array([[1.]]),np.array([[np.inf]])),
        ("shape_budget_rejected",np.zeros((1,131073)),np.zeros((131073,1))),
    ]:
        try:
            backend.tile(a,b)
        except ValueError:
            checks.append({"name":label,"passed":True})
        else:
            raise AssertionError(label)

    torch.manual_seed(42)
    module=torch.nn.Conv1d(5,7,1).eval().requires_grad_(False)
    original=torch.randn(2,5,9)
    upstream=torch.randn(2,7,9)
    x=original.clone().requires_grad_()
    expected=module(x);(expected*upstream).sum().backward();expected_dx=x.grad.clone()
    x=original.clone().requires_grad_()
    actual=candidate_conv_forward(module,x,backend);(actual*upstream).sum().backward()
    output_error=error_metrics(actual.detach().numpy(),expected.detach().numpy())
    gradient_error=error_metrics(x.grad.numpy(),expected_dx.numpy())
    assert output_error['relative_l2'] < 1e-5 and gradient_error['relative_l2'] < 1e-5
    # Independent central directional finite difference through ordinary conv1d.
    direction=torch.randn_like(original);direction/=direction.norm()
    epsilon=2.**-8
    with torch.no_grad():
        finite=float(((module(original+epsilon*direction)-module(original-epsilon*direction))*upstream).sum()/(2*epsilon))
    analytical=float((x.grad*direction).sum())
    assert abs(finite-analytical) <= 1e-3*max(1.,abs(analytical))
    checks.append({"name":"frozen_conv1x1_forward_backward_and_finite_difference","passed":True,
                   "output_error":output_error,"gradient_error":gradient_error,
                   "finite_difference":finite,"directional_gradient":analytical})
    return checks


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--ozaki-root',type=Path,default=DEFAULT_OZAKI)
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args()
    args.output.mkdir(parents=True,exist_ok=False)
    torch.set_num_threads(4)
    library,manifest=build_host_library(args.ozaki_root,args.output/'native')
    backend=HostCandidate(library)
    result={'schema':1,'scope':'host algebra and custom backward only','build':manifest,
            'host_long_double_mantissa_bits':backend.lib.probe_long_double_digits(),'android_long_double_mantissa_bits':113,
            'checks':run_checks(backend)}
    (args.output/'checks.json').write_text(json.dumps(result,indent=2,allow_nan=False)+'\n')
    print(json.dumps({'passed':len(result['checks']),'result':str(args.output/'checks.json')}))


if __name__=='__main__':
    main()
