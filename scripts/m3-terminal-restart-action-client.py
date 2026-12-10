#!/usr/bin/env python3
"""Run one Protocol 763 action against the server's exact durable Glass target."""

import argparse
import sys
from collections.abc import Sequence
from pathlib import Path

from protocol763.chunk import Observation
from protocol763.cli import main as run_client
from protocol763.hooks import Hooks
from protocol763.prepared import (
    TargetRecord,
    read_target_record,
    select_prepared_target as select_prepared_glass_target,
    validate_target_record,
    wait_for_target_record,
)
from protocol763.view import Selection, SelectionRequest

sys.dont_write_bytecode = True

__all__ = ["main", "read_target_record", "select_prepared_glass_target", "validate_target_record"]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--target-position-file", type=Path, required=True)
    parser.add_argument("--target-timeout", type=float, required=True)
    args, client_arguments = parser.parse_known_args()
    if not 1 <= args.target_timeout <= 600:
        parser.error("target timeout must be between 1 and 600 seconds")
    if not client_arguments:
        parser.error("Protocol 763 phase1 client arguments are required")
    target_file = args.target_position_file.expanduser()
    target: TargetRecord | None = None

    def select_server_prepared_glass(
        observations: Sequence[Observation], request: SelectionRequest
    ) -> Selection | None:
        nonlocal target
        if request.require_adjacent_pair or request.require_block_update:
            raise ValueError("terminal restart client only supports one exact Glass break action")
        if target is None:
            target = wait_for_target_record(target_file, args.target_timeout)
        return select_prepared_glass_target(observations, request, target)

    run_client(client_arguments, Hooks(select_target=select_server_prepared_glass))


if __name__ == "__main__":
    main()
