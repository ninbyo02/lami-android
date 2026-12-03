import unittest
from native_talker import VALIDATED_MODEL_HASHES

class HashTableRegression(unittest.TestCase):
    def test_allowlisted_hashes_have_sha256_format(self):
        for digest in VALIDATED_MODEL_HASHES:
            self.assertRegex(digest, r"\A[0-9a-f]{64}\Z")
    def test_expected_capacities_are_unique(self):
        self.assertEqual(sorted(VALIDATED_MODEL_HASHES.values()), [64,128,256])
