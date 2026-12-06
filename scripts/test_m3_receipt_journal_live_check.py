import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest import mock


SCRIPT = Path(__file__).with_name("m3-receipt-journal-live-check.py")
SPEC = importlib.util.spec_from_file_location("m3_receipt_journal_live_check", SCRIPT)
live_check = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(live_check)

WORLD_ID = "f59eb009-77d6-44d0-9cc2-9914409b64f4"
EPOCH_1 = "83c5f42f-2cf9-42f0-9581-c8479ce82a2a"
EPOCH_2 = "9f10b712-437e-4df8-9b7a-7d1e8ce64f21"


def summary_line(
    *,
    world_id=WORLD_ID,
    epoch=EPOCH_1,
    committed_high_water=1,
    current_revision=1,
    retained_records=1,
    physical_bytes=400,
    dedup_index_bytes=112,
    evicted_records=0,
    compactions=0,
    backpressure_events=0,
    admission_open="false",
    quarantined="false",
):
    return (
        "RS_FABRIC_M3_RECEIPT_JOURNAL_SUMMARY "
        f"world_id={world_id} "
        f"epoch={epoch} "
        f"committed_high_water={committed_high_water} "
        f"current_revision={current_revision} "
        f"retained_records={retained_records} "
        f"physical_bytes={physical_bytes} "
        f"dedup_index_bytes={dedup_index_bytes} "
        f"evicted_records={evicted_records} "
        f"compactions={compactions} "
        f"backpressure_events={backpressure_events} "
        f"admission_open={admission_open} "
        f"quarantined={quarantined}"
    )


def reconciled_line():
    return (
        "RS_FABRIC_M3_JAVA_WORLD_RUST_TIME_STARTUP_RECONCILED "
        "revision=1 owner=java checkpoint_empty=true checkpoint_live_match=true "
        "live_receipt_match=true rust_map=discarded baseline_restore=skipped"
    )


class ReceiptJournalLiveCheckTests(unittest.TestCase):
    def test_accepts_run1_committed_and_run2_without_a_journal(self):
        run1 = live_check.parse_and_validate_journal_summary(
            summary_line(),
            expected_world_id=WORLD_ID,
            expected_epoch=EPOCH_1,
        )
        self.assertEqual(run1["committedHighWater"], 1)
        self.assertEqual(run1["physicalBytes"], 400)
        self.assertFalse(run1["quarantined"])

        reconciled = live_check.validate_restart_reconciliation(reconciled_line())
        self.assertEqual(reconciled["baseline_restore"], "skipped")
        with tempfile.TemporaryDirectory() as temporary:
            cache = Path(temporary)
            live_check.validate_restart_has_no_journal(reconciled_line(), cache)
            with self.assertRaisesRegex(ValueError, "unexpectedly opened"):
                live_check.validate_restart_has_no_journal(summary_line(), cache)
            (cache / "rs-fabric-m3-receipt-journals").mkdir()
            with self.assertRaisesRegex(ValueError, "unexpectedly opened"):
                live_check.validate_restart_has_no_journal(reconciled_line(), cache)

    def test_rejects_missing_or_duplicate_summary_marker(self):
        with self.assertRaisesRegex(ValueError, "expected one M3 receipt journal summary"):
            live_check.parse_and_validate_journal_summary(
                "no summary here\n",
                expected_world_id=WORLD_ID,
                expected_epoch=EPOCH_1,
            )

        with self.assertRaisesRegex(ValueError, "expected one M3 receipt journal summary"):
            live_check.parse_and_validate_journal_summary(
                summary_line() + "\n" + summary_line(),
                expected_world_id=WORLD_ID,
                expected_epoch=EPOCH_1,
            )

    def test_rejects_world_id_and_epoch_mismatches(self):
        other_world = "11111111-2222-4333-8444-555555555555"
        with self.assertRaisesRegex(ValueError, "world_id"):
            live_check.parse_and_validate_journal_summary(
                summary_line(world_id=other_world),
                expected_world_id=WORLD_ID,
                expected_epoch=EPOCH_1,
            )

        with self.assertRaisesRegex(ValueError, "epoch"):
            live_check.parse_and_validate_journal_summary(
                summary_line(epoch=EPOCH_2),
                expected_world_id=WORLD_ID,
                expected_epoch=EPOCH_1,
            )

    def test_rejects_quarantined_open_admission_and_bad_counters(self):
        with self.assertRaisesRegex(ValueError, "quarantined=true"):
            live_check.parse_and_validate_journal_summary(
                summary_line(quarantined="true"),
                expected_world_id=WORLD_ID,
                expected_epoch=EPOCH_1,
            )

        with self.assertRaisesRegex(ValueError, "admission_open remained true"):
            live_check.parse_and_validate_journal_summary(
                summary_line(admission_open="true"),
                expected_world_id=WORLD_ID,
                expected_epoch=EPOCH_1,
            )

        with self.assertRaisesRegex(ValueError, "committed_high_water=1"):
            live_check.parse_and_validate_journal_summary(
                summary_line(committed_high_water=0),
                expected_world_id=WORLD_ID,
                expected_epoch=EPOCH_1,
            )

        with self.assertRaisesRegex(ValueError, "committed_high_water=1"):
            live_check.parse_and_validate_journal_summary(
                summary_line(retained_records=0),
                expected_world_id=WORLD_ID,
                expected_epoch=EPOCH_1,
            )

        with self.assertRaisesRegex(ValueError, "physical_bytes"):
            live_check.parse_and_validate_journal_summary(
                summary_line(physical_bytes=live_check.RECORD_FRAMING_BYTES),
                expected_world_id=WORLD_ID,
                expected_epoch=EPOCH_1,
            )

    def test_rejects_leftover_bin_or_compact_tmp_files_in_xdg_cache(self):
        with tempfile.TemporaryDirectory() as temporary:
            cache = Path(temporary) / "xdg-cache"
            journal_dir = cache / "rs-fabric-m3-receipt-journals"
            journal_dir.mkdir(parents=True)
            live_check.validate_no_leftover_journal_files(cache)

            bin_file = journal_dir / "journal-test.bin"
            bin_file.write_bytes(b"leftover")
            with self.assertRaisesRegex(ValueError, "leftover M3 receipt journal files"):
                live_check.validate_no_leftover_journal_files(cache)
            bin_file.unlink()

            tmp_file = journal_dir / "journal-test.bin.compact.tmp"
            tmp_file.write_bytes(b"leftover")
            with self.assertRaisesRegex(ValueError, "leftover M3 receipt journal files"):
                live_check.validate_no_leftover_journal_files(cache)

    def test_rejects_tmp_output_paths(self):
        with self.assertRaisesRegex(ValueError, "/tmp"):
            live_check.validate_external_output_path(
                Path("/tmp/rs-fabric-journal-evidence"), "evidence directory"
            )

    def test_rejects_output_inside_the_worktree_it_is_given(self):
        # A synthetic worktree outside /tmp isolates the worktree rule from where the checkout lives.
        worktree = Path("/rs-fabric-synthetic-worktree")
        with mock.patch.object(live_check, "ROOT", worktree):
            with self.assertRaisesRegex(ValueError, "outside the source worktree"):
                live_check.validate_external_output_path(
                    worktree / "evidence-inside-worktree", "evidence directory"
                )
            accepted = live_check.validate_external_output_path(
                Path("/rs-fabric-synthetic-evidence"), "evidence directory"
            )
            self.assertEqual(accepted, Path("/rs-fabric-synthetic-evidence"))

    def test_worktree_under_tmp_reports_the_tmp_rule_first(self):
        # The /tmp rule is checked before the worktree rule, so a checkout under /tmp must be
        # reported as an off-/tmp violation, not as a worktree-containment one.
        worktree = Path("/tmp/rs-fabric-synthetic-worktree")
        with mock.patch.object(live_check, "ROOT", worktree):
            with self.assertRaisesRegex(ValueError, "must remain off /tmp"):
                live_check.validate_external_output_path(
                    worktree / "evidence-inside-worktree", "evidence directory"
                )

    def test_in_tree_output_is_rejected_by_the_rule_that_applies_to_this_checkout(self):
        # Compares against the rule the script applies to the real checkout location, so the
        # test passes whether the repository lives under /tmp or not.
        in_tree = live_check.ROOT / "evidence-inside-worktree"
        if Path("/tmp") in (live_check.ROOT, *live_check.ROOT.parents):
            expected = "must remain off /tmp"
        else:
            expected = "outside the source worktree"
        with self.assertRaisesRegex(ValueError, expected):
            live_check.validate_external_output_path(in_tree, "evidence directory")

    def test_rejects_mismatched_runtime_build_record(self):
        source = {
            "sourceRevision": "a" * 40,
            "sourceTree": "b" * 40,
            "workingTreeClean": True,
        }
        good = {
            "schemaVersion": 1,
            "result": "passed",
            "command": live_check.RUNTIME_BUILD_COMMAND,
            "sourceRevision": "a" * 40,
            "sourceTree": "b" * 40,
            "runtimeSha256": "c" * 64,
        }
        self.assertEqual(
            live_check.validate_runtime_build_record(source, good, "c" * 64), good
        )

        bad = {**good, "runtimeSha256": "d" * 64}
        with self.assertRaisesRegex(ValueError, "runtime binary hash"):
            live_check.validate_runtime_build_record(source, bad, "c" * 64)


if __name__ == "__main__":
    unittest.main()
