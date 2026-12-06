from pathlib import Path
import os
import tempfile
import unittest

from artifacts import has_unexecuted_tool_call, html_downloads, html_snapshot


class HtmlArtifactsTest(unittest.TestCase):
    def test_revision_attaches_exact_saved_source_without_relying_on_model_transcription(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d, "game.html")
            path.write_text('<html>old</html>')
            before = html_snapshot(d)
            source = '<!doctype html>\n<html><script>const x = "```"; const y = "\\n";</script>更新版</html>'
            path.write_text(source)
            attached = html_downloads(d, before, '修正しました。')
            self.assertIn('````html\n' + source + '\n````', attached)
            self.assertIn('game.html', attached)
            self.assertEqual('', html_downloads(d, before, '```html\n' + source + '\n```'))

    def test_incomplete_html_and_outside_symlinks_cannot_be_downloaded(self):
        with tempfile.TemporaryDirectory() as d, tempfile.TemporaryDirectory() as outside:
            secret = Path(outside, 'private.html')
            secret.write_text('<html>private</html>')
            Path(d, 'escape.html').symlink_to(secret)
            Path(d, 'incomplete.html').write_text('<html><script>partial')
            os.mkfifo(Path(d, 'fifo.html'))
            self.assertEqual({}, html_snapshot(d))

    def test_failed_edit_labels_the_existing_download_as_incomplete(self):
        with tempfile.TemporaryDirectory() as d:
            Path(d, 'game.html').write_text('<html>last saved</html>')
            Path(d, 'other.html').write_text('<html>unrelated</html>')
            before = html_snapshot(d)
            attached = html_downloads(d, before, '修正は未完了', incomplete=True, references="p='game.html'")
            self.assertIn('今回の修正は未完了', attached)
            self.assertIn('last saved', attached)
            self.assertNotIn('unrelated', attached)
            self.assertEqual('', html_downloads(d, before, '一般の質問です'))

    def test_tool_markup_is_detected_but_fenced_examples_and_html_literals_are_not(self):
        self.assertTrue(has_unexecuted_tool_call('説明\n<tool_call>\n<function=write>\n本文'))
        self.assertFalse(has_unexecuted_tool_call('```xml\n<tool_call>\n</tool_call>\n```'))
        self.assertFalse(has_unexecuted_tool_call('````html\n<html><script>const s = `<tool_call>`;</script></html>\n````'))

    def test_failed_validation_offers_the_previous_document_and_never_the_broken_revision(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d, 'game.html')
            path.write_text('<html>previous source</html>')
            before = html_snapshot(d)
            path.write_text('<html><script>const = ;</script></html>')
            attached = html_downloads(d, before, 'game.html', incomplete=True, invalid_names=['game.html'])
            self.assertIn('previous source', attached)
            self.assertIn('修正前のHTML', attached)
            self.assertNotIn('const = ;', attached)


if __name__ == '__main__':
    unittest.main()
