from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import huggingface_models as models


class HuggingFaceModelsTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.source = self.root / "source"
        self.source.mkdir()
        (self.source / "router.bin").write_bytes(b"known model content")
        (self.source / "secret.env").write_text("private development information")
        (self.source / "runtime").mkdir()
        (self.source / "runtime" / "vendor.so").write_bytes(b"vendor binary")
        distribution = self.root / "distribution"
        (distribution / "cards").mkdir(parents=True)
        (distribution / "licenses").mkdir()
        (distribution / "cards" / "tiny.md").write_text("Model card\n")
        (distribution / "cards" / "tiny.NOTICE").write_text("Upstream notice\n")
        (distribution / "licenses" / "license.txt").write_text("License\n")
        row = models.file_entry(self.source / "router.bin", "router.bin")
        row.update(source="model", source_path="router.bin")
        self.recipe = {"repo_id": "ninbyo02/test-model", "files": [row], "card": "tiny.md",
                       "licenses": ["license.txt"], "runtime": {"soc": "test"},
                       "status": "candidate", "provenance": {"base_checkpoint_revision": None}}
        patch = mock.patch.object(models, "CATALOG", {"namespace": "ninbyo02", "components": {"tiny": self.recipe}})
        patch.start()
        self.addCleanup(patch.stop)
        patch = mock.patch.object(models, "DISTRIBUTION", distribution)
        patch.start()
        self.addCleanup(patch.stop)
        self.output = self.root / "release"

    def prepare(self):
        return models.prepare("tiny", {"model": self.source}, self.output)

    def test_packages_only_allowlisted_bytes_and_keeps_originals(self):
        manifest = self.prepare()
        self.assertEqual(manifest["repo_id"], "ninbyo02/test-model")
        self.assertFalse((self.output / "secret.env").exists())
        self.assertFalse((self.output / "runtime").exists())
        self.assertTrue((self.source / "runtime" / "vendor.so").exists())
        self.assertNotIn(str(self.source), (self.output / "release-manifest.json").read_text())
        models.verify(self.output, "tiny")

    def test_bad_source_hash_never_leaves_a_finished_or_partial_release(self):
        (self.source / "router.bin").write_bytes(b"wrong model content")
        with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
            self.prepare()
        self.assertFalse(self.output.exists())
        self.assertEqual(list(self.root.glob(".release-*")), [])

    def test_existing_output_is_preserved(self):
        self.output.mkdir()
        (self.output / "keep").write_text("existing release")
        with self.assertRaisesRegex(ValueError, "already exists"):
            self.prepare()
        self.assertEqual((self.output / "keep").read_text(), "existing release")

    def test_hash_rewriting_cannot_replace_the_pinned_model(self):
        manifest = self.prepare()
        payload = self.output / "router.bin"
        payload.write_bytes(b"different model content")
        for row in manifest["files"]:
            if row["name"] == "router.bin":
                row.update(models.file_entry(payload, "router.bin"))
        models.write_json(self.output / "release-manifest.json", manifest)
        with self.assertRaisesRegex(ValueError, "Missing/truncated file|SHA-256 mismatch"):
            models.verify(self.output, "tiny")

    def test_extra_file_is_rejected_before_contacting_hub(self):
        self.prepare()
        (self.output / "secret.env").write_text("secret")
        with mock.patch.object(models, "hub") as connection:
            with self.assertRaisesRegex(ValueError, "file set differs"):
                models.upload("tiny", self.output)
            connection.assert_not_called()

    def test_release_symlinks_are_rejected(self):
        self.prepare()
        (self.output / "router.bin").unlink()
        (self.output / "router.bin").symlink_to(self.source / "router.bin")
        with self.assertRaisesRegex(ValueError, "symlink"):
            models.verify(self.output, "tiny")

    def fake_hub(self, private=True, username="ninbyo02"):
        api = mock.Mock()
        api.whoami.return_value = {"name": username}
        api.repo_info.return_value = SimpleNamespace(private=private)
        api.upload_folder.return_value = SimpleNamespace(oid="a" * 40, commit_url="https://example.test/commit")
        library = SimpleNamespace(HfApi=lambda: api, errors=SimpleNamespace(RepositoryNotFoundError=LookupError))
        return library, api

    def test_public_repo_and_wrong_account_are_rejected_without_writes(self):
        self.prepare()
        for private, username in [(False, "ninbyo02"), (True, "different-user")]:
            library, api = self.fake_hub(private, username)
            with self.subTest(private=private, username=username), mock.patch.object(models, "hub", return_value=library):
                with self.assertRaises(ValueError):
                    models.upload("tiny", self.output)
                api.create_repo.assert_not_called()
                api.upload_folder.assert_not_called()

    def test_upload_uses_private_repo_and_exact_file_allowlist(self):
        self.prepare()
        library, api = self.fake_hub()
        with mock.patch.object(models, "hub", return_value=library):
            result = models.upload("tiny", self.output)
        self.assertEqual(result["revision"], "a" * 40)
        api.create_repo.assert_called_once_with(repo_id="ninbyo02/test-model", repo_type="model", private=True, exist_ok=True)
        allowed = set(api.upload_folder.call_args.kwargs["allow_patterns"])
        actual = {path.relative_to(self.output).as_posix() for path in self.output.rglob("*") if path.is_file()}
        self.assertEqual(allowed, actual)

    def test_download_requires_immutable_revision_before_contacting_hub(self):
        with mock.patch.object(models, "hub") as connection:
            for revision in ("main", "v1.0", "abc123", "../main"):
                with self.subTest(revision=revision), self.assertRaisesRegex(ValueError, "commit SHA"):
                    models.download("tiny", revision, self.output)
            connection.assert_not_called()

    def test_unsafe_paths_are_rejected(self):
        for name in (".", "..", "../secret", "/tmp/secret", "a//b", "a/../b", ".git/config", "a\\b", "a\nb"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                models.safe_name(name)


if __name__ == "__main__":
    unittest.main()
