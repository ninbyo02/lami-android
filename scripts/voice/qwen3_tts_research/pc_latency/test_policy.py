import argparse
import unittest
from policy import request_policy, keepalive_value

def args(**changes):
    values=dict(startup_policy='token-budget',startup_ms=160,pcm_capacity_ms=2000,
        long_response_tokens=512,long_startup_ms=960,llm_keep_alive_seconds=600)
    values.update(changes)
    return argparse.Namespace(**values)

class PolicyTests(unittest.TestCase):
    def test_boundary_uses_actual_request_budget(self):
        for tokens,expected in [(96,160),(256,160),(511,160),(512,960),(2048,960)]:
            with self.subTest(tokens=tokens):
                selected,decision=request_policy(args(),tokens)
                self.assertEqual(selected.startup_ms,expected)
                self.assertEqual(decision['response_max_tokens'],tokens)
                self.assertEqual(decision['effective_startup_ms'],expected)
    def test_requested_settings_and_dynamic_fields_are_preserved(self):
        original=args(pulse_null=False,pulse_process=True)
        selected,decision=request_policy(original,2048)
        self.assertIsNot(selected,original)
        self.assertEqual(original.startup_ms,160)
        self.assertEqual(decision['requested_startup_ms'],160)
        self.assertTrue(selected.pulse_process)
        self.assertFalse(selected.pulse_null)
    def test_fixed_policy_preserves_existing_behavior(self):
        selected,_=request_policy(args(startup_policy='fixed',llm_keep_alive_seconds=120),2048)
        self.assertEqual(selected.startup_ms,160)
        self.assertEqual(keepalive_value(selected),'120s')
    def test_long_budget_never_reduces_requested_reserve(self):
        selected,_=request_policy(args(startup_ms=1200),2048)
        self.assertEqual(selected.startup_ms,1200)
    def test_reserve_cannot_exceed_capacity(self):
        with self.assertRaises(ValueError):request_policy(args(pcm_capacity_ms=800),2048)
    def test_retention_is_bounded_and_request_local(self):
        self.assertEqual(keepalive_value(args()),'600s')
        for seconds in [0,59,1801]:
            with self.assertRaises(ValueError):keepalive_value(args(llm_keep_alive_seconds=seconds))
    def test_invalid_token_budget_is_rejected(self):
        for tokens in [0,-1,1.5,True]:
            with self.assertRaises(ValueError):request_policy(args(),tokens)
if __name__=='__main__':unittest.main()
