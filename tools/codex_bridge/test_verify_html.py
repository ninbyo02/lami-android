from pathlib import Path
import tempfile
import unittest

from verify_html import verify_html


class VerifyHtmlTest(unittest.TestCase):
    def test_javascript_failures_are_reported_without_publishing_an_invalid_file(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d, 'game.html')
            path.write_text('<html><script>const = ;</script></html>')
            self.assertIn('SyntaxError', '\n'.join(verify_html(path)))
            path.write_text('<html><script>const separator="\\n";</script></html>')
            self.assertEqual([], verify_html(path))

    def test_missing_document_end_and_unclosed_scripts_are_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d, 'game.html')
            for source in ['<html>unfinished', '<html><script>never closed</html>']:
                path.write_text(source)
                self.assertTrue(verify_html(path))
