"""Observe X11 window focus without changing it while running a child command.

This observer only reads X11 properties. It cannot establish compositor focus
on a Wayland session, so it refuses to report a focus pass for Wayland or an
unknown host session type. It never records window IDs or titles or sends input.
"""

import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import time


ACTIVE_WINDOW_PATTERN = re.compile(r"window id # (0x[0-9a-fA-F]+)")


def parse_active_window(output):
    match = ACTIVE_WINDOW_PATTERN.search(output)
    return match.group(1).lower() if match else None


def visible_window_count(output):
    return sum(bool(line.strip()) for line in output.splitlines())


def visible_window_count_from_result(result):
    if result.returncode == 0:
        return visible_window_count(result.stdout)
    if result.returncode == 1 and not result.stdout.strip() and not result.stderr.strip():
        return 0
    return None


def persistent_log_path(path, label):
    resolved = Path(path).resolve()
    if resolved == Path("/tmp") or Path("/tmp") in resolved.parents:
        raise ValueError(f"{label} must be on persistent storage, not /tmp")
    resolved.parent.mkdir(parents=True, exist_ok=True)
    return resolved


def resolve_host_session_type(declared, environment):
    """Prefer explicit Wayland evidence over a caller's X11 declaration."""
    session_type = environment.get("XDG_SESSION_TYPE", "").lower()
    if session_type == "wayland":
        return "wayland", "XDG_SESSION_TYPE"
    if environment.get("WAYLAND_DISPLAY"):
        return "wayland", "WAYLAND_DISPLAY"
    if declared == "unknown" and session_type == "x11":
        return "x11", "XDG_SESSION_TYPE"
    return declared, "explicit"


def observe_sample(host_environment, pattern, baseline, started_at):
    active_result = subprocess.run(
        ["xprop", "-root", "_NET_ACTIVE_WINDOW"],
        env=host_environment,
        check=False,
        capture_output=True,
        text=True,
        timeout=3,
    )
    active_window = (
        parse_active_window(active_result.stdout)
        if active_result.returncode == 0
        else None
    )
    client_result = subprocess.run(
        ["xdotool", "search", "--onlyvisible", "--name", pattern],
        env=host_environment,
        check=False,
        capture_output=True,
        text=True,
        timeout=3,
    )
    client_count = visible_window_count_from_result(client_result)
    record = {
        "elapsedMilliseconds": round((time.monotonic() - started_at) * 1000),
        "activeWindowQuerySucceeded": active_window is not None,
        "activeWindowMatchesBaseline": (
            active_window == baseline if active_window is not None and baseline is not None else None
        ),
        "visiblePrismMinecraftWindowCount": client_count,
    }
    return active_window, record


def terminate_child(process):
    if process.poll() is not None:
        return
    try:
        os.killpg(process.pid, signal.SIGINT)
    except ProcessLookupError:
        pass
    try:
        process.wait(timeout=10)
    except subprocess.TimeoutExpired:
        try:
            os.killpg(process.pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            process.wait(timeout=5)


def interrupt_on_sigterm(signum, _frame):
    raise KeyboardInterrupt(f"observer received {signal.Signals(signum).name}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host-display", required=True)
    parser.add_argument(
        "--host-session-type",
        required=True,
        choices=("x11", "wayland", "unknown"),
        help="desktop session owning --host-display; only x11 can be fully observed here",
    )
    parser.add_argument("--host-xauthority", type=Path)
    parser.add_argument("--observation-log", type=Path, required=True)
    parser.add_argument("--child-log", type=Path, required=True)
    parser.add_argument("--interval-seconds", type=float, default=0.5)
    parser.add_argument("--baseline-samples", type=int, default=5)
    parser.add_argument("--post-samples", type=int, default=5)
    parser.add_argument("--window-pattern", default="Minecraft|Prism")
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()

    if not args.command:
        parser.error("provide the child command after --")
    if args.command[0] == "--":
        args.command = args.command[1:]
    if not args.command:
        parser.error("child command is empty")
    if args.interval_seconds <= 0 or args.baseline_samples < 1 or args.post_samples < 0:
        parser.error("sample interval must be positive; baseline must be >=1; post must be >=0")

    observation_log = persistent_log_path(args.observation_log, "observation log")
    child_log = persistent_log_path(args.child_log, "child log")
    if observation_log == child_log:
        parser.error("observation log and child log must be different files")
    host_environment = os.environ.copy()
    host_environment["DISPLAY"] = args.host_display
    if args.host_xauthority is not None:
        host_environment["XAUTHORITY"] = str(args.host_xauthority)
    host_session_type, host_session_type_source = resolve_host_session_type(
        args.host_session_type, host_environment
    )

    started_at = time.monotonic()
    records = []
    baseline = None
    baseline_stable = True
    max_visible_windows = 0
    query_failures = 0

    with observation_log.open("w", encoding="utf-8") as output:
        metadata = {
            "type": "metadata",
            "hostDisplay": args.host_display,
            "hostSessionType": host_session_type,
            "declaredHostSessionType": args.host_session_type,
            "hostSessionTypeSource": host_session_type_source,
            "focusMeasurementSource": "xprop-and-xdotool-x11-only",
            "focusObservationComplete": host_session_type == "x11",
            "hostXauthorityOverrideProvided": args.host_xauthority is not None,
            "intervalSeconds": args.interval_seconds,
            "baselineSamples": args.baseline_samples,
            "postSamples": args.post_samples,
            "windowPattern": args.window_pattern,
            "windowIdsAndTitlesRecorded": False,
            "hostInputSent": False,
        }
        output.write(json.dumps(metadata, sort_keys=True) + "\n")
        output.flush()

        if host_session_type != "x11":
            summary = {
                "type": "summary",
                "result": "inconclusive: refusing to launch child because X11-only observation cannot establish host compositor focus",
                "hostSessionType": host_session_type,
                "declaredHostSessionType": args.host_session_type,
                "hostSessionTypeSource": host_session_type_source,
                "focusMeasurementSource": "xprop-and-xdotool-x11-only",
                "focusObservationComplete": False,
                "activeWindowStable": None,
                "x11ActiveWindowStable": None,
                "childStarted": False,
                "childExitCode": None,
                "sampleCount": 0,
                "queryFailures": 0,
                "maxVisiblePrismMinecraftWindowCount": 0,
                "durationMilliseconds": round((time.monotonic() - started_at) * 1000),
            }
            output.write(json.dumps(summary, sort_keys=True) + "\n")
            output.flush()
            return 3

        for index in range(args.baseline_samples):
            active, record = observe_sample(
                host_environment, args.window_pattern, baseline, started_at
            )
            if baseline is None:
                baseline = active
            elif active is None or active != baseline:
                baseline_stable = False
            record["phase"] = "baseline"
            record["sample"] = index + 1
            records.append(record)
            output.write(json.dumps(record, sort_keys=True) + "\n")
            output.flush()
            if active is None:
                query_failures += 1
            if record["visiblePrismMinecraftWindowCount"] is None:
                query_failures += 1
            else:
                max_visible_windows = max(
                    max_visible_windows, record["visiblePrismMinecraftWindowCount"]
                )
            if index + 1 < args.baseline_samples:
                time.sleep(min(args.interval_seconds, 0.1))

        if baseline is None:
            summary = {
                "type": "summary",
                "result": "host active-window query failed before child launch",
                "focusObservationComplete": False,
                "childStarted": False,
                "sampleCount": len(records),
                "queryFailures": query_failures,
            }
            output.write(json.dumps(summary, sort_keys=True) + "\n")
            output.flush()
            return 2

        sample_number = 0
        process = None
        child_exit = None
        previous_sigterm_handler = signal.signal(signal.SIGTERM, interrupt_on_sigterm)
        try:
            with child_log.open("wb") as child_output:
                process = subprocess.Popen(
                    args.command,
                    env=os.environ.copy(),
                    stdout=child_output,
                    stderr=subprocess.STDOUT,
                    start_new_session=True,
                )
                while process.poll() is None:
                    active, record = observe_sample(
                        host_environment, args.window_pattern, baseline, started_at
                    )
                    sample_number += 1
                    record["phase"] = "child"
                    record["sample"] = sample_number
                    records.append(record)
                    output.write(json.dumps(record, sort_keys=True) + "\n")
                    output.flush()
                    if active is None or record["visiblePrismMinecraftWindowCount"] is None:
                        query_failures += 1
                    if record["visiblePrismMinecraftWindowCount"] is not None:
                        max_visible_windows = max(
                            max_visible_windows,
                            record["visiblePrismMinecraftWindowCount"],
                        )
                    time.sleep(args.interval_seconds)
                child_exit = process.wait()

            for index in range(args.post_samples):
                time.sleep(min(args.interval_seconds, 0.1))
                active, record = observe_sample(
                    host_environment, args.window_pattern, baseline, started_at
                )
                record["phase"] = "post"
                record["sample"] = index + 1
                records.append(record)
                output.write(json.dumps(record, sort_keys=True) + "\n")
                output.flush()
                if active is None or record["visiblePrismMinecraftWindowCount"] is None:
                    query_failures += 1
                if record["visiblePrismMinecraftWindowCount"] is not None:
                    max_visible_windows = max(
                        max_visible_windows,
                        record["visiblePrismMinecraftWindowCount"],
                    )
        finally:
            signal.signal(signal.SIGTERM, signal.SIG_IGN)
            try:
                if process is not None:
                    terminate_child(process)
            finally:
                signal.signal(signal.SIGTERM, previous_sigterm_handler)

        x11_focus_stable = baseline_stable and query_failures == 0 and all(
            record["activeWindowMatchesBaseline"] is True
            for record in records
            if record["phase"] != "baseline" or record["sample"] > 1
        )
        focus_observation_complete = True
        if x11_focus_stable:
            result = "pass"
        else:
            result = "fail: X11 active window changed or a focus query failed"
        summary = {
            "type": "summary",
            "childExitCode": child_exit,
            "childStarted": process is not None,
            "sampleCount": len(records),
            "result": result,
            "hostSessionType": host_session_type,
            "declaredHostSessionType": args.host_session_type,
            "hostSessionTypeSource": host_session_type_source,
            "focusMeasurementSource": "xprop-and-xdotool-x11-only",
            "focusObservationComplete": focus_observation_complete,
            "activeWindowStable": x11_focus_stable if focus_observation_complete else None,
            "x11ActiveWindowStable": x11_focus_stable,
            "queryFailures": query_failures,
            "maxVisiblePrismMinecraftWindowCount": max_visible_windows,
            "durationMilliseconds": round((time.monotonic() - started_at) * 1000),
        }
        output.write(json.dumps(summary, sort_keys=True) + "\n")
        output.flush()

    if not x11_focus_stable:
        return 4
    return child_exit if child_exit is not None else 1


if __name__ == "__main__":
    sys.exit(main())
