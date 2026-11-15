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

    def make_report(self, directory, *, connected=True, alter_hash=False, nested_hash=None):
        screenshot = directory / "minecraft.xwd"
        screenshot.write_bytes(b"bounded screenshot fixture")
        digest = hashlib.sha256(screenshot.read_bytes()).hexdigest()
        if alter_hash:
            digest = "0" * 64
        nested_client = {
            "clientConnectionObserved": connected,
            "failure": None,
            "wrapperExitCode": 0,
            "visualWorldLoadReview": "REQUIRED",
            "realClientLoginAndWorldLoadPassed": False,
            "screenshot": str(screenshot),
            "screenshotSha256": nested_hash if nested_hash is not None else digest,
        }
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
                    "rustCandidate": {
                        "threeServerRestarts": [
                            {"cycle": 1, "realMinecraftClient": nested_client},
                            {"cycle": 2, "realMinecraftClient": None},
                        ]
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
            nested_client = updated["rustCandidate"]["threeServerRestarts"][0]["realMinecraftClient"]

            self.assertTrue(updated["m2RealMinecraftClientPassed"])
            self.assertTrue(updated["realMinecraftClient"]["realClientLoginAndWorldLoadPassed"])
            self.assertEqual("PASS", updated["visualReview"]["status"])
            self.assertEqual(digest, updated["realMinecraftClient"]["visualWorldLoadReview"]["screenshotSha256"])
            self.assertTrue(nested_client["realClientLoginAndWorldLoadPassed"])
            self.assertEqual(
                updated["realMinecraftClient"]["visualWorldLoadReview"],
                nested_client["visualWorldLoadReview"],
            )
            self.assertEqual(updated["realMinecraftClient"]["screenshotSha256"], nested_client["screenshotSha256"])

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

    def test_visual_review_rejects_nested_screenshot_hash_mismatch(self):
        with self.temporary_directory() as temporary:
            report_path = self.make_report(Path(temporary), nested_hash="0" * 64)

            with self.assertRaisesRegex(RuntimeError, "cycle 0 screenshot SHA-256 differs"):
                review.record_visual_review(report_path, confirmed=True)

            unchanged = json.loads(report_path.read_text(encoding="utf-8"))
            self.assertFalse(unchanged["m2RealMinecraftClientPassed"])

    def test_visual_review_rejects_nested_screenshot_path_mismatch(self):
        with self.temporary_directory() as temporary:
            directory = Path(temporary)
            report_path = self.make_report(directory)
            report = json.loads(report_path.read_text(encoding="utf-8"))
            other_screenshot = directory / "different-screenshot.xwd"
            other_screenshot.write_bytes((directory / "minecraft.xwd").read_bytes())
            report["rustCandidate"]["threeServerRestarts"][0]["realMinecraftClient"]["screenshot"] = str(
                other_screenshot
            )
            report_path.write_text(json.dumps(report), encoding="utf-8")

            with self.assertRaisesRegex(RuntimeError, "cycle 0 screenshot path differs"):
                review.record_visual_review(report_path, confirmed=True)

            unchanged = json.loads(report_path.read_text(encoding="utf-8"))
            self.assertFalse(unchanged["m2RealMinecraftClientPassed"])

    def test_visual_review_requires_explicit_confirmation(self):
        with self.temporary_directory() as temporary:
            report_path = self.make_report(Path(temporary))

            with self.assertRaisesRegex(RuntimeError, "--confirm-world-loaded"):
                review.record_visual_review(report_path)


if __name__ == "__main__":
    unittest.main()
