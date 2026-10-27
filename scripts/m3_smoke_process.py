"""Small subprocess cleanup primitive shared by the M3 runtime smoke scripts."""

import os
import time
from subprocess import TimeoutExpired


def process_group_is_alive(process_group_id):
    """Return whether a POSIX process group still has a member."""
    try:
        os.killpg(process_group_id, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    return True


def _wait_for_process_and_group(process, timeout, process_group_is_alive):
    deadline = time.monotonic() + timeout
    while True:
        process_alive = process.poll() is None
        group_alive = process_group_is_alive is not None and process_group_is_alive()
        if not process_alive and not group_alive:
            return True

        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return False

        if process_alive:
            try:
                process.wait(timeout=min(remaining, 0.05))
            except TimeoutExpired:
                pass
        else:
            time.sleep(min(remaining, 0.05))


def terminate_and_reap(process, timeout, terminate, kill, process_group_is_alive=None):
    """Stop and reap a child and any tracked process-group descendants."""
    if process is None:
        return True

    process_alive = process.poll() is None
    group_alive = process_group_is_alive is not None and process_group_is_alive()
    if not process_alive and not group_alive:
        return True

    try:
        terminate()
    except ProcessLookupError:
        pass

    if _wait_for_process_and_group(process, timeout, process_group_is_alive):
        return True

    try:
        kill()
    except ProcessLookupError:
        pass

    return _wait_for_process_and_group(process, timeout, process_group_is_alive)
