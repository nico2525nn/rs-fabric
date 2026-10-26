"""Small subprocess cleanup primitive shared by the M3 runtime smoke scripts."""

from subprocess import TimeoutExpired


def terminate_and_reap(process, timeout, terminate, kill):
    """Stop and reap a child, tolerating it exiting between timeout and SIGKILL."""
    if process is None or process.poll() is not None:
        return True

    try:
        terminate()
    except ProcessLookupError:
        pass

    try:
        process.wait(timeout=timeout)
    except TimeoutExpired:
        try:
            kill()
        except ProcessLookupError:
            pass
        try:
            process.wait(timeout=timeout)
        except TimeoutExpired:
            return False

    return process.poll() is not None
