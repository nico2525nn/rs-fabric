from __future__ import annotations

import hashlib
import importlib.util
from pathlib import Path
import unittest
from unittest import mock


SCRIPT = Path(__file__).with_name("m3-hybrid-tick-authority-audit.py")
SPEC = importlib.util.spec_from_file_location("m3_hybrid_tick_authority_audit", SCRIPT)
audit_module = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(audit_module)


DOMAINS = audit_module.DOMAINS
DIMENSIONS = audit_module.DIMENSIONS


def live_log() -> bytes:
    domain_counts = []
    for dimension in DIMENSIONS:
        for domain in DOMAINS:
            count = 300 if dimension != "minecraft:overworld" and domain in (
                "entities", "block_entities"
            ) else 621
            domain_counts.append(f"{dimension}/{domain}={count}")
    lines = [
        "RS_FABRIC_M3_PLAYER_ACTION_SUMMARY generation=1 start_packets=1 stop_packets=1 world_change=true action_transaction_committed=true",
        "RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY rust_time_ticks=621 domain_world_ticks=1863 domain_server_ticks=621 all_other_domain_masks=java marker_block_writes=0 java_time_fallback_ticks=minecraft:the_end=621|minecraft:the_nether=621",
        "RS_FABRIC_M3_WORLD_OWNER_FINAL dimension=minecraft:overworld rust_mask=4 java_mask=2043",
        "RS_FABRIC_M3_WORLD_OWNER_FINAL dimension=minecraft:the_end rust_mask=0 java_mask=2047",
        "RS_FABRIC_M3_WORLD_OWNER_FINAL dimension=minecraft:the_nether rust_mask=0 java_mask=2047",
        "RS_FABRIC_M3_WORLD_DOMAIN_SUMMARY server_ticks=621 world_ticks=1863 dimension_domain_counts=" + "|".join(domain_counts),
        "RS_FABRIC_M3_WORLD_DISPATCH_SUMMARY server_ticks=621 world_ticks=1863 dimension_counts=minecraft:overworld=621|minecraft:the_end=621|minecraft:the_nether=621",
        "RS_FABRIC_M3_TICK_PHASE_COUNTS world=621",
        "RS_FABRIC_M3_WORLD_OWNER_FINAL_MAP dimensions=3 assignments=minecraft:overworld,4,2043|minecraft:the_end,0,2047|minecraft:the_nether,0,2047",
    ]
    return ("\n".join(lines) + "\n").encode("utf-8")


def manifest(log: bytes) -> dict:
    return {
        "result": "passed",
        "capturedAtUtc": audit_module.RUN_IDENTITY["capturedAtUtc"],
        "minecraft": "1.20.1",
        "protocol": 763,
        "githubActionsDispatched": False,
        "worldIdentityPreserved": True,
        "runtimeExitCode": 0,
        "failureBoundary": "participant-file",
        "sourceRevision": audit_module.RUN_IDENTITY["sourceRevision"],
        "sourceTree": audit_module.RUN_IDENTITY["sourceTree"],
        "runtimeSha256": audit_module.RUN_IDENTITY["runtimeSha256"],
        "worldId": audit_module.RUN_IDENTITY["worldId"],
        "faultServerLog": {"path": "fault-server.log", "sha256": hashlib.sha256(log).hexdigest()},
        "recovery": {
            "outcome": "promoted",
            "world_id": audit_module.RUN_IDENTITY["worldId"],
            "sequence": "621",
            "revision": "1",
            "position": "0,81,-28",
            "digest": "d" * 64,
            "after_state_id": "0",
        },
        "restartReadback": {"stateId": 0, "position": [0, 81, -28]},
        "restartExitCode": 0,
        "ownerAction": {
            "participantForceFailure": {"boundary": "file"},
            "durableReceiptAccepted": False,
            "packetGateReleased": False,
            "participantSequence": 621,
            "revision": 1,
            "intentDigest": "d" * 64,
            "position": [0, 81, -28],
        },
        "queuedPeer": {
            "onlyOwnerStartStopDispatched": True,
            "peerStoppedBeforeStopPacket": True,
            "bothSessionsRetired": True,
            "ownerGeneration": 1,
            "peerGeneration": 2,
            "queuedStartGeneration": 2,
            "queuedStartOwnerGeneration": 1,
        },
    }


class M3HybridTickAuthorityAuditTests(unittest.TestCase):
    def setUp(self):
        self.log = live_log()
        self.result = manifest(self.log)

    def test_accepts_live_hybrid_tick_and_player_action_run(self):
        report = audit_module.audit(self.result, self.log)
        self.assertEqual(report["result"], "passed")
        self.assertEqual(report["serverTicks"], 621)
        self.assertEqual(report["worldTicks"], 1863)
        self.assertEqual(
            report["dimensionOwnerMasks"]["minecraft:overworld"], {"rust": 4, "java": 2043}
        )
        self.assertEqual(report["playerActionGeneration"], 1)
        self.assertEqual(report["queuedPeerGeneration"], 2)
        self.assertFalse(report["githubActionsDispatched"])
        self.assertEqual(report["faultServerLogSha256"], hashlib.sha256(self.log).hexdigest())

    def test_rejects_log_hash_mismatch(self):
        self.result["faultServerLog"]["sha256"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "log SHA-256 differs"):
            audit_module.audit(self.result, self.log)

    def test_rejects_duplicate_tick_summary(self):
        summary = next(
            line for line in self.log.decode().splitlines()
            if line.startswith("RS_FABRIC_M3_RUST_WORLD_TIME_SUMMARY ")
        )
        altered = self.log + (summary + "\n").encode()
        self.result = manifest(altered)
        with self.assertRaisesRegex(ValueError, "one Rust-time marker"):
            audit_module.audit(self.result, altered)

    def test_rejects_world_phase_or_dispatch_tick_mismatch(self):
        altered = self.log.replace(
            b"RS_FABRIC_M3_TICK_PHASE_COUNTS world=621",
            b"RS_FABRIC_M3_TICK_PHASE_COUNTS world=620",
        )
        self.result = manifest(altered)
        with self.assertRaisesRegex(ValueError, "world phase count differs"):
            audit_module.audit(self.result, altered)

    def test_rejects_missing_dimension_dispatch(self):
        altered = self.log.replace(
            b"dimension_counts=minecraft:overworld=621|minecraft:the_end=621|minecraft:the_nether=621",
            b"dimension_counts=minecraft:overworld=621|minecraft:the_end=621",
        )
        self.result = manifest(altered)
        with self.assertRaisesRegex(ValueError, "exactly one world dispatch per server tick"):
            audit_module.audit(self.result, altered)

    def test_rejects_non_partitioning_domain_masks(self):
        altered = self.log.replace(
            b"rust_mask=4 java_mask=2043", b"rust_mask=4 java_mask=2047", 1
        ).replace(
            b"minecraft:overworld,4,2043", b"minecraft:overworld,4,2047", 1
        )
        self.result = manifest(altered)
        with mock.patch.dict(
            audit_module.OWNER_MASKS,
            {"minecraft:overworld": (4, 2047)},
        ):
            with self.assertRaisesRegex(ValueError, "disjoint, complete domain partition"):
                audit_module.audit(self.result, altered)

    def test_rejects_owner_map_that_does_not_match_dimension_rows(self):
        altered = self.log.replace(
            b"minecraft:overworld,4,2043", b"minecraft:overworld,0,2047", 1
        )
        self.result = manifest(altered)
        with self.assertRaisesRegex(ValueError, "final owner map differs"):
            audit_module.audit(self.result, altered)

    def test_rejects_missing_world_domain(self):
        first_domain = f"{DIMENSIONS[0]}/{DOMAINS[0]}=621".encode()
        altered = self.log.replace(first_domain + b"|", b"", 1)
        self.result = manifest(altered)
        with self.assertRaisesRegex(ValueError, "world-domain counts differ"):
            audit_module.audit(self.result, altered)

    def test_rejects_player_action_not_committed(self):
        altered = self.log.replace(b"action_transaction_committed=true", b"action_transaction_committed=false")
        self.result = manifest(altered)
        with self.assertRaisesRegex(ValueError, "live player action did not commit"):
            audit_module.audit(self.result, altered)

    def test_rejects_failed_run_manifest(self):
        self.result["result"] = "failed"
        with self.assertRaisesRegex(ValueError, "run manifest result must be 'passed'"):
            audit_module.audit(self.result, self.log)

    def test_rejects_hosted_actions_evidence(self):
        self.result["githubActionsDispatched"] = True
        with self.assertRaisesRegex(ValueError, "githubActionsDispatched must be False"):
            audit_module.audit(self.result, self.log)

    def test_rejects_source_identity_outside_the_pinned_live_run(self):
        self.result["sourceRevision"] = "0" * 40
        with self.assertRaisesRegex(ValueError, "sourceRevision differs"):
            audit_module._check_pinned_identity(self.result)


if __name__ == "__main__":
    unittest.main()
