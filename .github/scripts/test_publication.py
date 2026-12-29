"""用内存中的 Maven 文件集验证发布中断后的重试行为。"""

from pathlib import Path
from unittest import TestCase
from unittest.mock import patch
from urllib.error import HTTPError

from publication import SUFFIXES, needs_upload


class PublicationTest(TestCase):
    def setUp(self):
        self.files = {Path("module" + suffix): suffix.encode() for suffix in SUFFIXES}

    def test_new_version(self):
        self.assertTrue(needs_upload(self.files, {}.get))

    def test_identical_version(self):
        self.assertFalse(needs_upload(self.files, self.files.get))

    def test_partial_publication(self):
        partial = self.files.copy()
        partial.pop(Path("module.module"))
        with self.assertRaises(ValueError):
            needs_upload(self.files, partial.get)

    def test_conflict(self):
        conflicting = {**self.files, Path("module.jar"): b"other"}
        with self.assertRaises(ValueError):
            needs_upload(self.files, conflicting.get)

    @patch("publication.urlopen")
    def test_only_not_found_means_missing(self, request):
        request.side_effect = HTTPError("", 404, "", {}, None)
        self.assertTrue(needs_upload(self.files))
        request.side_effect = HTTPError("", 403, "", {}, None)
        with self.assertRaises(HTTPError):
            needs_upload(self.files)
