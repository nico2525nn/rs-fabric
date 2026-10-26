#!/usr/bin/env python3
"""Unit tests for exact installed M3 player-action evidence correlation."""

import importlib.util
from pathlib import Path
import unittest


SCRIPT = Path(__file__).with_name("m3-installed-player-session-smoke.py")
SPEC = importlib.util.spec_from_file_location("m3_installed_player_session_smoke", SCRIPT)
smoke = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(smoke)


WORLD_ID = "1d1e1bec-198f-42ea-afd9-27554ae28bc0"
EPOCH = "010c24a7-4dbc-44aa-8c94-edd24354743f"
SNAPSHOT_IDEMPOTENCY_KEY = "27c92735-fb96-4032-a3ec-f6d6aaf090e7"
ACTION_IDEMPOTENCY_KEY = "437b6687-bc5b-4f2f-8ed8-88bb6808538a"
PLAYER_UUID = "0b3b0760-e994-7486-2655-b73835a0ddb2"
POSITION = (39, 70, -53)


def action_evidence(client_ack_sequences="2,3", before_state_id=519):
    runtime_output = "\n".join(
        (
            f"{smoke.WORLD_READY} world_id={WORLD_ID} level=action-world "
            "marker_prepared=false marker_registered=false owner=java",
            f"{smoke.SESSION_COMPLETE} generation=1 uuid={PLAYER_UUID} username=M3Installed",
            f"{smoke.PLAYER_ACTION_WORLD_SNAPSHOT} world_id={WORLD_ID} epoch={EPOCH} "
            f"idempotency_key={SNAPSHOT_IDEMPOTENCY_KEY} sequence=374 generation=1 "
            f"player_uuid={PLAYER_UUID} dimension=minecraft:overworld "
            f"position={POSITION[0]},{POSITION[1]},{POSITION[2]} block=minecraft:air state_id=0 "
            f"action_receipt=v1:1:{ACTION_IDEMPOTENCY_KEY}:2:3:minecraft:glass:{before_state_id}",
            "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_COMMITTED "
            f"world_id={WORLD_ID} epoch={EPOCH} operation_sequence=1 "
            f"idempotency_key={ACTION_IDEMPOTENCY_KEY} generation=1 uuid={PLAYER_UUID} "
            "dimension=minecraft:overworld "
            f"position=class_2338{{x={POSITION[0]}, y={POSITION[1]}, z={POSITION[2]}}} "
            "expected=minecraft:glass result=minecraft:air state_id=0 "
            "vanilla_handler=true server_thread=true durable=false",
        )
    )
    client_output = (
        "M3_PLAYER_BLOCK_BREAK_OK "
        f"position=({POSITION[0]}, {POSITION[1]}, {POSITION[2]}) "
        f"glass_update=True initial_state_id=519 unpaired_abort_sent=True "
        f"start_ack=True stop_ack=True sequence_start=1 sequence_end=3 "
        f"ack_sequences={client_ack_sequences} air_update=True final_state_id=0 packets=122\n"
        "LOGIN_AND_CHUNKS_OK login_success=1 game_join=1 chunk_data=77\n"
    )
    return runtime_output, client_output


class InstalledM3PlayerActionEvidenceTests(unittest.TestCase):
    def test_correlates_distinct_snapshot_and_action_keys_on_intermediary_block_pos(self):
        runtime_output, client_output = action_evidence()

        result = smoke.verify_player_action_identity(runtime_output, client_output)

        self.assertEqual(WORLD_ID, result["worldId"])
        self.assertEqual("action-world", result["worldName"])
        self.assertEqual(SNAPSHOT_IDEMPOTENCY_KEY, result["snapshotIdempotencyKey"])
        self.assertEqual(PLAYER_UUID, result["playerUuid"])
        self.assertEqual(list(POSITION), result["position"])
        self.assertEqual(
            f"v1:1:{ACTION_IDEMPOTENCY_KEY}:2:3:minecraft:glass:519",
            result["worldReceipt"],
        )

    def test_rejects_a_client_action_sequence_or_before_state_mismatch(self):
        runtime_output, client_output = action_evidence(client_ack_sequences="2,4")
        with self.assertRaisesRegex(RuntimeError, "do not share one world/player/action identity"):
            smoke.verify_player_action_identity(runtime_output, client_output)

        runtime_output, client_output = action_evidence(before_state_id=518)
        with self.assertRaisesRegex(RuntimeError, "do not share one world/player/action identity"):
            smoke.verify_player_action_identity(runtime_output, client_output)


if __name__ == "__main__":
    unittest.main()
