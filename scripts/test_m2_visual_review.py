#!/usr/bin/env python3
"""Tests for visual-review provenance on M2 real-client screenshots."""

import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("m2-record-visual-review.py")
SPEC = importlib.util.spec_from_file_location("m2_record_visual_review", SCRIPT)
review = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(review)


class M2VisualReviewTests(unittest.TestCase):
    def temporary_directory(self):
        # The production review helper intentionally rejects /tmp evidence.
        # Keep these small test fixtures under the checked-out workspace too.
        return tempfile.TemporaryDirectory(dir=Path(__file__).resolve().parents[1])

    def make_report(self, directory, *, connected=True, alter_hash=False):
        screenshot = directory / "minecraft.xwd"
        screenshot.write_bytes(b"bounded screenshot fixture")
        digest = hashlib.sha256(screenshot.read_bytes()).hexdigest()
        if alter_hash:
            digest = "0" * 64
        report_path = directory / "m2-report.json"
        report_path.write_text(
            json.dumps(
                {
                    "m2RealMinecraftClientPassed": False,
                    "realMinecraftClient": {
                        "clientConnectionObserved": connected,
                        "failure": None,
                        "wrapperExitCode": 0,
                        "screenshot": str(screenshot),
                        "screenshotSha256": digest,
                    },
                }
            ),
            encoding="utf-8",
        )
        return report_path

    def test_visual_review_binds_pass_to_exact_screenshot_hash(self):
        with self.temporary_directory() as temporary:
            directory = Path(temporary)
            report_path = self.make_report(directory)

            digest = review.record_visual_review(report_path, confirmed=True)
            updated = json.loads(report_path.read_text(encoding="utf-8"))

            self.assertTrue(updated["m2RealMinecraftClientPassed"])
            self.assertTrue(updated["realMinecraftClient"]["realClientLoginAndWorldLoadPassed"])
            self.assertEqual("PASS", updated["visualReview"]["status"])
            self.assertEqual(digest, updated["realMinecraftClient"]["visualWorldLoadReview"]["screenshotSha256"])

    def test_visual_review_rejects_unconnected_client(self):
        with self.temporary_directory() as temporary:
            report_path = self.make_report(Path(temporary), connected=False)

            with self.assertRaisesRegex(RuntimeError, "no observed real-client connection"):
                review.record_visual_review(report_path, confirmed=True)

    def test_visual_review_rejects_screenshot_hash_mismatch(self):
        with self.temporary_directory() as temporary:
            report_path = self.make_report(Path(temporary), alter_hash=True)

            with self.assertRaisesRegex(RuntimeError, "SHA-256 does not match"):
                review.record_visual_review(report_path, confirmed=True)

    def test_visual_review_requires_explicit_confirmation(self):
        with self.temporary_directory() as temporary:
            report_path = self.make_report(Path(temporary))

            with self.assertRaisesRegex(RuntimeError, "--confirm-world-loaded"):
                review.record_visual_review(report_path)


if __name__ == "__main__":
    unittest.main()
