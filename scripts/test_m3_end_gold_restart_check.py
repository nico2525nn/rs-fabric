import hashlib
import importlib.util
import json
import sys
import tempfile
import unittest
from pathlib import Path


SCRIPT = Path(__file__).with_name("m3-end-gold-restart-check.py")
SPEC = importlib.util.spec_from_file_location("m3_end_gold_restart_check", SCRIPT)
CHECK = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = CHECK
SPEC.loader.exec_module(CHECK)


def report_data():
    return {
        "result": "passed",
        "sourceRevision": "1" * 40,
        "sourceTree": "2" * 40,
        "workingTreeClean": True,
        "worldId": "00000000-0000-4000-8000-000000000001",
        "sequence": 1,
        "dimension": "minecraft:the_end",
        "position": [100, 200, 0],
        "block": "minecraft:gold_block",
        "protocol": 763,
        "stateId": 2091,
        "rustCallbackWriteAuthorized": True,
        "fabricCallbackMutationObserved": True,
        "endGoldObservedAfterRestart": True,
        "playerDimensionAfterRestart": "minecraft:the_end",
    }


class EndGoldRestartCheckTests(unittest.TestCase):
    def verify(self, data, *, expected_sha256=None, outside=False):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / "evidence"
            root.mkdir()
            report = Path(temporary) / "outside.json" if outside else root / "report.json"
            report.write_text(json.dumps(data), encoding="utf-8")
            return CHECK.verify_report(report, evidence_root=root, expected_sha256=expected_sha256)

    def test_accepts_real_callback_path_and_end_gold_after_restart(self):
        summary = self.verify(report_data())
        self.assertTrue(summary["rustCallbackWriteAuthorized"])
        self.assertTrue(summary["endGoldObservedAfterRestart"])
        self.assertEqual(summary["stateId"], 2091)

    def test_rejects_when_real_server_callback_path_was_not_observed(self):
        data = report_data()
        data["fabricCallbackMutationObserved"] = False
        with self.assertRaisesRegex(ValueError, "did not leave End Gold"):
            self.verify(data)

    def test_rejects_when_end_gold_is_missing_after_restart(self):
        data = report_data()
        data["endGoldObservedAfterRestart"] = False
        with self.assertRaisesRegex(ValueError, "did not leave End Gold"):
            self.verify(data)

    def test_rejects_out_of_evidence_report_and_hash_mismatch(self):
        with self.assertRaisesRegex(ValueError, "outside the task-owned evidence"):
            self.verify(report_data(), outside=True)
        data = report_data()
        with self.assertRaisesRegex(ValueError, "hash does not match"):
            self.verify(data, expected_sha256=hashlib.sha256(b"different").hexdigest())


if __name__ == "__main__":
    unittest.main()
