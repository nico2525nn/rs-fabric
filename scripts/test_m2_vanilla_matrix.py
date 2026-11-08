#!/usr/bin/env python3
"""Pure-function coverage for M2's evidence classification."""

import importlib.util
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from unittest import mock


SCRIPT = Path(__file__).with_name("m2-vanilla-matrix.py")
SPEC = importlib.util.spec_from_file_location("m2_vanilla_matrix", SCRIPT)
m2 = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(m2)


INTERRUPT_FIXTURE_RUNNER = """
import importlib.util, os, pathlib, signal, subprocess, sys
script = pathlib.Path(sys.argv[1])
spec = importlib.util.spec_from_file_location("m2_vanilla_matrix_interrupt", script)
m2 = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m2)
pid_path = pathlib.Path(sys.argv[2])
waiter_path = pathlib.Path(sys.argv[3])
cleanup_path = pathlib.Path(sys.argv[4])
spawned_path = pathlib.Path(sys.argv[5])
mode = sys.argv[6]

def publish(path, value):
    pending = path.with_suffix(path.suffix + ".tmp")
    pending.write_text(value, encoding="ascii")
    pending.replace(path)

child = None
spawn_interrupts = []

def defer_termination_until_child_is_owned(signum, _frame):
    if child is None:
        spawn_interrupts.append(signum)
        return
    raise KeyboardInterrupt(f"received {signal.Signals(signum).name} after child ownership")

try:
    real_stop = m2.stop_grouped_process
    def record_cleanup(process, cleanup_timeout, nested_group_manifest=None):
        if process is child:
            publish(cleanup_path, "entered")
        return real_stop(process, cleanup_timeout, nested_group_manifest)
    m2.stop_grouped_process = record_cleanup

    real_wait = subprocess.Popen.wait
    def announce_protected_wait(process, timeout=None):
        if process is child and timeout == 60:
            publish(waiter_path, "entered")
        return real_wait(process, timeout=timeout)
    subprocess.Popen.wait = announce_protected_wait

    termination_signals = (signal.SIGINT, signal.SIGTERM)
    previous_termination_handlers = {
        signum: signal.getsignal(signum) for signum in termination_signals
    }
    for signum in termination_signals:
        signal.signal(signum, defer_termination_until_child_is_owned)
    try:
        if mode in ("interrupt-spawn", "terminate-spawn"):
            real_popen = subprocess.Popen
            def interrupt_before_popen_returns(*args, **kwargs):
                spawned_child = real_popen(*args, **kwargs)
                publish(spawned_path, str(spawned_child.pid))
                signum = signal.SIGTERM if mode == "terminate-spawn" else signal.SIGINT
                os.kill(os.getpid(), signum)
                return spawned_child
            subprocess.Popen = interrupt_before_popen_returns
        child = subprocess.Popen(
            [sys.executable, "-c", "import time; time.sleep(30)"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            start_new_session=True,
        )
    finally:
        signal.signal(signal.SIGINT, previous_termination_handlers[signal.SIGINT])
        # The production main() converts SIGTERM into KeyboardInterrupt so the
        # protected wait can enter the same grouped-process cleanup path.
        signal.signal(signal.SIGTERM, m2.convert_sigterm_to_keyboard_interrupt)
    if spawn_interrupts:
        names = ",".join(signal.Signals(signum).name for signum in spawn_interrupts)
        raise KeyboardInterrupt(f"{names} arrived while Popen was transferring child ownership")
    publish(spawned_path, str(child.pid))

    if mode == "fail-publish":
        real_replace = pathlib.Path.replace
        def reject_pid_publication(path, target):
            if pathlib.Path(target) == pid_path:
                raise OSError("injected PID publication failure")
            return real_replace(path, target)
        pathlib.Path.replace = reject_pid_publication

    publish(pid_path, str(child.pid))
    m2.wait_for_grouped_process(
        child, 60, 2, "interrupt fixture", pathlib.Path("fixture.log")
    )
except KeyboardInterrupt:
    raise SystemExit(130)
except OSError:
    raise SystemExit(1)
finally:
    if child is not None:
        with m2.deferred_termination_signals(defer_entry_interrupts=True):
            if child.poll() is None:
                m2.stop_grouped_process(child, 2)
"""


def start_interrupt_fixture(root, mode):
    root = Path(root)
    pid_file = root / "child-pgid"
    waiter_file = root / "waiter-entered"
    cleanup_file = root / "cleanup-entered"
    spawned_file = root / "child-spawned"
    runner = subprocess.Popen(
        [
            sys.executable,
            "-c",
            INTERRUPT_FIXTURE_RUNNER,
            str(SCRIPT),
            str(pid_file),
            str(waiter_file),
            str(cleanup_file),
            str(spawned_file),
            mode,
        ],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        start_new_session=True,
    )
    return runner, pid_file, waiter_file, cleanup_file, spawned_file


def passing_cycle():
    def fragmented(profile):
        frame_bytes = [5, 4]
        if profile == "one-byte":
            sizes_by_frame = [[1] * size for size in frame_bytes]
        else:
            sizes_by_frame = [[1, 1, 3], [1, 3]]
        return {
            "profile": profile,
            "login": {
                "loginSuccessPackets": 1,
                "gameJoinPackets": 1,
                "setCompressionPackets": 1,
                "compressedPackets": 49,
                "keepAliveResponses": 1,
                "chunkDataPackets": 49,
                "clientInformationSent": True,
                "spawnChunk": [0, 0],
                "uniqueChunkCoordinates": [[0, 0]],
                "clientWriteFragmentation": {
                    "strategy": "application_write_fragmentation",
                    "profile": profile,
                    "tcpNoDelay": True,
                    "requestedInterWriteDelayMs": 1,
                    "frameCount": 2,
                    "frameBytes": frame_bytes,
                    "writeSizesByFrame": sizes_by_frame,
                    "writeCount": sum(map(len, sizes_by_frame)),
                    "bytesSent": sum(frame_bytes),
                    "wireSegmentBoundariesObserved": False,
                },
            },
        }

    return {
        "status": {"version": {"name": "1.20.1", "protocol": 763}},
        "login": {
            "loginSuccessPackets": 1,
            "gameJoinPackets": 1,
            "setCompressionPackets": 1,
            "compressedPackets": 49,
            "keepAliveResponses": 1,
            "chunkDataPackets": 49,
            "clientInformationSent": True,
            "spawnChunk": [0, 0],
            "uniqueChunkCoordinates": [[0, 0]],
        },
        "fragmentationProbes": [fragmented("one-byte"), fragmented("uneven")],
        "invalidPacketProbes": {
            "protocol": 763,
            "allRejected": True,
            "allOutcomesObserved": True,
            "compressionMismatchObservationSeconds": 5.0,
            "cases": [
                {
                    "name": name,
                    "serverClosedConnection": True,
                    "closeSignal": "eof",
                    "inputBytes": 5,
                    "inputSha256": "a" * 64,
                }
                for name in (
                    "overlong-frame-length-varint",
                    "truncated-frame-after-finite-length",
                    "unknown-login-packet-id-3-before-login-start",
                    "compressed-packet-uncompressed-length-mismatch",
                )
            ],
        },
        "postInvalidPacketHealth": {
            "status": {"version": {"name": "1.20.1", "protocol": 763}},
            "login": {
                "loginSuccessPackets": 1,
                "gameJoinPackets": 1,
                "setCompressionPackets": 1,
                "compressedPackets": 49,
                "keepAliveResponses": 1,
                "chunkDataPackets": 49,
                "clientInformationSent": True,
                "spawnChunk": [0, 0],
                "uniqueChunkCoordinates": [[0, 0]],
            },
        },
    }


def java_passing_cycle():
    cycle = passing_cycle()
    compression_case = cycle["invalidPacketProbes"]["cases"][3]
    compression_case.update(
        {
            "serverClosedConnection": False,
            "closeSignal": "timeout",
            "observationSeconds": 5.0,
            "responseBytesObserved": 70_000,
        }
    )
    cycle["invalidPacketProbes"]["allRejected"] = False
    return cycle


class VanillaMatrixEvidenceTest(unittest.TestCase):
    def test_java_runtime_version_skips_java_tool_options_banner(self):
        result = subprocess.CompletedProcess(
            args=["/jdk/bin/java", "-version"],
            returncode=0,
            stdout="",
            stderr=(
                "Picked up JAVA_TOOL_OPTIONS: -XX:+UseG1GC\n"
                'openjdk version "17.0.15" 2025-04-15\n'
                "OpenJDK Runtime Environment (build 17.0.15+6)\n"
            ),
        )
        with mock.patch.object(m2.subprocess, "run", return_value=result) as run:
            version = m2.java_runtime_version("/jdk/bin/java")

        self.assertEqual('openjdk version "17.0.15" 2025-04-15', version)
        run.assert_called_once_with(
            ["/jdk/bin/java", "-version"],
            check=True,
            capture_output=True,
            text=True,
        )

    def test_java_runtime_version_fails_if_output_has_no_version_line(self):
        result = subprocess.CompletedProcess(
            args=["/jdk/bin/java", "-version"],
            returncode=0,
            stdout="",
            stderr="Picked up JAVA_TOOL_OPTIONS: -XX:+UseG1GC\n",
        )
        with mock.patch.object(m2.subprocess, "run", return_value=result):
            with self.assertRaisesRegex(RuntimeError, "did not report a recognizable runtime version"):
                m2.java_runtime_version("/jdk/bin/java")

    def test_java_wrapper_has_cleanup_margin_after_inner_server_timeout(self):
        self.assertGreater(m2.JAVA_RUNNER_TIMEOUT_SECONDS, m2.JAVA_SERVER_TIMEOUT_SECONDS)
        self.assertGreaterEqual(
            m2.JAVA_RUNNER_TIMEOUT_SECONDS - m2.JAVA_SERVER_TIMEOUT_SECONDS,
            120,
        )

    def test_java_runner_reaps_live_descendants_left_in_its_process_group(self):
        sleeper = "import time; time.sleep(30)"
        parent = (
            "import subprocess,sys,time; "
            f"subprocess.Popen([sys.executable, '-c', {sleeper!r}]); "
            "time.sleep(0.2)"
        )
        process = subprocess.Popen(
            [sys.executable, "-c", parent],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            start_new_session=True,
        )
        process_group_id = process.pid
        try:
            with self.assertRaisesRegex(RuntimeError, "child processes remained"):
                m2.wait_for_grouped_process(
                    process,
                    10,
                    1,
                    "test runner",
                    Path("test-runner.log"),
                )
            self.assertEqual([], m2.process_group_members(process_group_id))
        finally:
            if m2.process_group_members(process_group_id):
                m2.terminate_process_group(process_group_id, grace_seconds=1)

    def test_sigint_reaps_a_separately_grouped_child_runner(self):
        with tempfile.TemporaryDirectory() as directory:
            runner, pid_file, waiter_file, cleanup_file, _spawned_file = (
                start_interrupt_fixture(directory, "interrupt")
            )
            child_group = None
            try:
                deadline = time.monotonic() + 5
                while time.monotonic() < deadline and not pid_file.exists():
                    if runner.poll() is not None:
                        self.fail("interrupt fixture exited before publishing its child group")
                    time.sleep(0.01)
                self.assertTrue(pid_file.is_file(), "interrupt fixture did not publish its child group")
                child_group = int(pid_file.read_text(encoding="ascii"))
                deadline = time.monotonic() + 5
                while time.monotonic() < deadline and not waiter_file.exists():
                    if runner.poll() is not None:
                        self.fail("interrupt fixture exited before entering its protected wait")
                    time.sleep(0.01)
                self.assertTrue(
                    waiter_file.is_file(),
                    "interrupt fixture did not enter the protected wait before SIGINT",
                )
                os.kill(runner.pid, signal.SIGINT)
                self.assertEqual(130, runner.wait(timeout=10))
                self.assertTrue(
                    cleanup_file.is_file(),
                    "SIGINT did not enter the grouped-process cleanup path",
                )
                self.assertEqual([], m2.process_group_members(child_group))
            finally:
                if runner.poll() is None:
                    runner.kill()
                    runner.wait(timeout=5)
                if child_group is not None and m2.process_group_members(child_group):
                    m2.terminate_process_group(child_group, grace_seconds=1)

    def test_sigterm_reaps_a_separately_grouped_child_runner(self):
        with tempfile.TemporaryDirectory() as directory:
            runner, pid_file, waiter_file, cleanup_file, _spawned_file = (
                start_interrupt_fixture(directory, "terminate")
            )
            child_group = None
            try:
                deadline = time.monotonic() + 5
                while time.monotonic() < deadline and not pid_file.exists():
                    if runner.poll() is not None:
                        self.fail("SIGTERM fixture exited before publishing its child group")
                    time.sleep(0.01)
                self.assertTrue(pid_file.is_file(), "SIGTERM fixture did not publish its child group")
                child_group = int(pid_file.read_text(encoding="ascii"))
                deadline = time.monotonic() + 5
                while time.monotonic() < deadline and not waiter_file.exists():
                    if runner.poll() is not None:
                        self.fail("SIGTERM fixture exited before entering its protected wait")
                    time.sleep(0.01)
                self.assertTrue(
                    waiter_file.is_file(),
                    "SIGTERM fixture did not enter the protected wait before termination",
                )
                os.kill(runner.pid, signal.SIGTERM)
                self.assertEqual(130, runner.wait(timeout=10))
                self.assertTrue(
                    cleanup_file.is_file(),
                    "SIGTERM did not enter the grouped-process cleanup path",
                )
                self.assertEqual([], m2.process_group_members(child_group))
            finally:
                if runner.poll() is None:
                    runner.kill()
                    runner.wait(timeout=5)
                if child_group is not None and m2.process_group_members(child_group):
                    m2.terminate_process_group(child_group, grace_seconds=1)

    def test_pid_publication_failure_cleans_up_the_spawned_child_group(self):
        with tempfile.TemporaryDirectory() as directory:
            runner, _pid_file, _waiter_file, cleanup_file, spawned_file = (
                start_interrupt_fixture(directory, "fail-publish")
            )
            child_group = None
            try:
                self.assertEqual(1, runner.wait(timeout=10))
                self.assertTrue(spawned_file.is_file(), "fixture did not record its spawned child")
                child_group = int(spawned_file.read_text(encoding="ascii"))
                self.assertTrue(
                    cleanup_file.is_file(),
                    "publication failure did not enter the child-group cleanup path",
                )
                self.assertEqual([], m2.process_group_members(child_group))
            finally:
                if runner.poll() is None:
                    runner.kill()
                    runner.wait(timeout=5)
                if child_group is not None and m2.process_group_members(child_group):
                    m2.terminate_process_group(child_group, grace_seconds=1)

    def test_sigint_during_popen_handoff_cleans_up_the_spawned_child_group(self):
        with tempfile.TemporaryDirectory() as directory:
            runner, _pid_file, _waiter_file, cleanup_file, spawned_file = (
                start_interrupt_fixture(directory, "interrupt-spawn")
            )
            child_group = None
            try:
                self.assertEqual(130, runner.wait(timeout=10))
                self.assertTrue(spawned_file.is_file(), "fixture did not record its spawned child")
                child_group = int(spawned_file.read_text(encoding="ascii"))
                self.assertTrue(
                    cleanup_file.is_file(),
                    "SIGINT during Popen handoff did not enter the cleanup path",
                )
                self.assertEqual([], m2.process_group_members(child_group))
            finally:
                if runner.poll() is None:
                    runner.kill()
                    runner.wait(timeout=5)
                if child_group is not None and m2.process_group_members(child_group):
                    m2.terminate_process_group(child_group, grace_seconds=1)

    def test_sigterm_during_popen_handoff_cleans_up_the_spawned_child_group(self):
        with tempfile.TemporaryDirectory() as directory:
            runner, _pid_file, _waiter_file, cleanup_file, spawned_file = (
                start_interrupt_fixture(directory, "terminate-spawn")
            )
            child_group = None
            try:
                self.assertEqual(130, runner.wait(timeout=10))
                self.assertTrue(spawned_file.is_file(), "fixture did not record its spawned child")
                child_group = int(spawned_file.read_text(encoding="ascii"))
                self.assertTrue(
                    cleanup_file.is_file(),
                    "SIGTERM during Popen handoff did not enter the cleanup path",
                )
                self.assertEqual([], m2.process_group_members(child_group))
            finally:
                if runner.poll() is None:
                    runner.kill()
                    runner.wait(timeout=5)
                if child_group is not None and m2.process_group_members(child_group):
                    m2.terminate_process_group(child_group, grace_seconds=1)

    def test_supervisor_reaps_multiple_nested_groups_when_wrapper_ignores_sigint(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            manifest = root / "groups.txt"
            marker = root / "groups.json"
            runner_code = """
import importlib.util, json, pathlib, signal, subprocess, sys, time
script = pathlib.Path(sys.argv[1])
spec = importlib.util.spec_from_file_location("m2_vanilla_matrix_nested", script)
m2 = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m2)
manifest = pathlib.Path(sys.argv[2])
children = [
    m2.spawn_registered_process_group(
        [sys.executable, "-c", "import signal,time; signal.signal(signal.SIGINT, signal.SIG_IGN); time.sleep(60)"],
        manifest,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    for _ in range(2)
]
pathlib.Path(sys.argv[3]).write_text(json.dumps([child.pid for child in children]), encoding="ascii")
signal.signal(signal.SIGINT, signal.SIG_IGN)
time.sleep(60)
"""
            wrapper = subprocess.Popen(
                [sys.executable, "-c", runner_code, str(SCRIPT), str(manifest), str(marker)],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                start_new_session=True,
            )
            nested_groups = []
            try:
                deadline = time.monotonic() + 5
                while time.monotonic() < deadline and not marker.is_file():
                    if wrapper.poll() is not None:
                        self.fail("nested-group fixture exited before publishing its process groups")
                    time.sleep(0.01)
                self.assertTrue(marker.is_file(), "nested-group fixture did not publish its process groups")
                nested_groups = json.loads(marker.read_text(encoding="ascii"))
                self.assertEqual(2, len(nested_groups))
                self.assertEqual(nested_groups, m2.read_process_groups(manifest))

                m2.stop_grouped_process(wrapper, 0.1, manifest)

                self.assertIsNotNone(wrapper.poll())
                for process_group_id in nested_groups:
                    self.assertEqual([], m2.process_group_members(process_group_id))
            finally:
                if wrapper.poll() is None:
                    wrapper.kill()
                    wrapper.wait(timeout=5)
                for process_group_id in nested_groups:
                    if m2.process_group_members(process_group_id):
                        m2.terminate_process_group(process_group_id, grace_seconds=1)

    def test_failed_nested_group_cleanup_does_not_skip_other_groups_or_wrapper_reaping(self):
        with tempfile.TemporaryDirectory() as directory:
            manifest = Path(directory) / "groups.txt"
            wrapper = subprocess.Popen(
                [
                    sys.executable,
                    "-c",
                    "import signal,time; signal.signal(signal.SIGINT, signal.SIG_IGN); time.sleep(60)",
                ],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                start_new_session=True,
            )
            real_terminate_process_group = m2.terminate_process_group
            attempted_groups = []

            def terminate_with_one_persistent_failure(process_group_id, *, grace_seconds=5):
                attempted_groups.append(process_group_id)
                if process_group_id == 202:
                    raise TimeoutError("injected unkillable nested group")
                if process_group_id == wrapper.pid:
                    return real_terminate_process_group(
                        process_group_id,
                        grace_seconds=grace_seconds,
                    )
                return {"terminated": True, "remainingPids": []}

            try:
                with (
                    mock.patch.object(
                        m2,
                        "active_registered_process_groups",
                        side_effect=[[201, 202], [201, 202], [202]],
                    ),
                    mock.patch.object(
                        m2,
                        "terminate_process_group",
                        side_effect=terminate_with_one_persistent_failure,
                    ),
                ):
                    with self.assertRaisesRegex(RuntimeError, "202"):
                        m2.stop_grouped_process(wrapper, 0.05, manifest)

                self.assertEqual([202, 201], attempted_groups[:2])
                self.assertIn(wrapper.pid, attempted_groups)
                self.assertIsNotNone(
                    wrapper.poll(),
                    "wrapper was not reaped after nested cleanup failed",
                )
                self.assertEqual([], m2.process_group_members(wrapper.pid))
            finally:
                if wrapper.poll() is None:
                    wrapper.kill()
                    wrapper.wait(timeout=5)

    def test_repeated_sigint_during_nested_cleanup_is_deferred_until_reaped(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            manifest = root / "groups.txt"
            marker = root / "runner.json"
            runner_code = """
import importlib.util, json, pathlib, signal, subprocess, sys, time
script = pathlib.Path(sys.argv[1])
spec = importlib.util.spec_from_file_location("m2_vanilla_matrix_second_interrupt", script)
m2 = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m2)
manifest = pathlib.Path(sys.argv[2])
children = [
    m2.spawn_registered_process_group(
        [sys.executable, "-c", "import signal,time; signal.signal(signal.SIGINT, signal.SIG_IGN); time.sleep(60)"],
        manifest,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    for _ in range(2)
]
wrapper = subprocess.Popen(
    [sys.executable, "-c", "import signal,time; signal.signal(signal.SIGINT, signal.SIG_IGN); time.sleep(60)"],
    stdout=subprocess.DEVNULL,
    stderr=subprocess.DEVNULL,
    start_new_session=True,
)
pathlib.Path(sys.argv[3]).write_text(
    json.dumps({"children": [child.pid for child in children], "wrapper": wrapper.pid}),
    encoding="ascii",
)
try:
    m2.wait_for_grouped_process(
        wrapper, 60, 1, "nested interrupt fixture", pathlib.Path("fixture.log"), manifest
    )
except KeyboardInterrupt:
    raise SystemExit(130)
"""
            runner = subprocess.Popen(
                [sys.executable, "-c", runner_code, str(SCRIPT), str(manifest), str(marker)],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                start_new_session=True,
            )
            nested_groups = []
            try:
                deadline = time.monotonic() + 5
                while time.monotonic() < deadline and not marker.is_file():
                    if runner.poll() is not None:
                        self.fail("nested interrupt fixture exited before publishing its process groups")
                    time.sleep(0.01)
                self.assertTrue(marker.is_file(), "nested interrupt fixture did not publish its process groups")
                fixture = json.loads(marker.read_text(encoding="ascii"))
                nested_groups = fixture["children"]

                os.kill(runner.pid, signal.SIGINT)
                time.sleep(0.1)
                os.kill(runner.pid, signal.SIGINT)

                self.assertEqual(130, runner.wait(timeout=10))
                self.assertEqual([], m2.process_group_members(fixture["wrapper"]))
                for process_group_id in nested_groups:
                    self.assertEqual([], m2.process_group_members(process_group_id))
            finally:
                if runner.poll() is None:
                    runner.kill()
                    runner.wait(timeout=5)
                for process_group_id in nested_groups:
                    if m2.process_group_members(process_group_id):
                        m2.terminate_process_group(process_group_id, grace_seconds=1)

    def test_timeout_cleanup_preserves_mask_after_post_syscall_interrupt(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            manifest = root / "groups.txt"
            runner_code = """
import importlib.util, json, pathlib, signal, subprocess, sys
script = pathlib.Path(sys.argv[1])
spec = importlib.util.spec_from_file_location("m2_vanilla_matrix_mask_entry_interrupt", script)
m2 = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m2)
import process_group_registry
manifest = pathlib.Path(sys.argv[2])
original_mask = signal.pthread_sigmask(signal.SIG_BLOCK, set())
child = m2.spawn_registered_process_group(
    [sys.executable, "-c", "import time; time.sleep(60)"],
    manifest,
    stdout=subprocess.DEVNULL,
    stderr=subprocess.DEVNULL,
)
wrapper = subprocess.Popen(
    [sys.executable, "-c", "import time; time.sleep(60)"],
    stdout=subprocess.DEVNULL,
    stderr=subprocess.DEVNULL,
    start_new_session=True,
)
real_block = process_group_registry.block_termination_signals
mask_attempts = []
def interrupt_after_first_mask_application():
    mask_attempts.append(True)
    real_block()
    if len(mask_attempts) == 1:
        raise KeyboardInterrupt("injected after cleanup signal mask application")
process_group_registry.block_termination_signals = interrupt_after_first_mask_application
try:
    try:
        m2.wait_for_grouped_process(
            wrapper, 0.05, 0.05, "timeout mask-entry fixture", pathlib.Path("fixture.log"), manifest
        )
    except KeyboardInterrupt as error:
        outcome = f"interrupted:{error}"
    else:
        outcome = "completed"
    restored_mask = signal.pthread_sigmask(signal.SIG_BLOCK, set())
    cleanup_state = {
        "wrapperReturnCode": wrapper.poll(),
        "wrapperMembers": m2.process_group_members(wrapper.pid),
        "nestedReturnCode": child.poll(),
        "nestedMembers": m2.process_group_members(child.pid),
        "signalMaskRestored": restored_mask == original_mask,
    }
finally:
    if wrapper.poll() is None:
        m2.terminate_process_group(wrapper.pid, grace_seconds=1)
        wrapper.wait(timeout=5)
    if child.poll() is None:
        m2.terminate_process_group(child.pid, grace_seconds=1)
    child.wait(timeout=5)
print(json.dumps({
    "outcome": outcome,
    "maskAttempts": len(mask_attempts),
    "cleanupState": cleanup_state,
    "originalMask": sorted(int(item) for item in original_mask),
    "observedMask": sorted(int(item) for item in restored_mask),
}))
"""
            runner = subprocess.run(
                [sys.executable, "-c", runner_code, str(SCRIPT), str(manifest)],
                capture_output=True,
                text=True,
                timeout=15,
                check=False,
                start_new_session=True,
            )

            self.assertEqual(0, runner.returncode, runner.stderr)
            result = json.loads(runner.stdout)
            self.assertEqual("interrupted:injected after cleanup signal mask application", result["outcome"])
            self.assertEqual(2, result["maskAttempts"], "cleanup must retry mask acquisition after the interrupt")
            cleanup_state = result["cleanupState"]
            self.assertIsNotNone(cleanup_state["wrapperReturnCode"], "timeout cleanup did not reap its wrapper")
            self.assertEqual([], cleanup_state["wrapperMembers"])
            self.assertIsNotNone(cleanup_state["nestedReturnCode"], "timeout cleanup did not reap its registered process")
            self.assertEqual([], cleanup_state["nestedMembers"])
            self.assertTrue(cleanup_state["signalMaskRestored"], result)
            self.assertEqual(result["originalMask"], result["observedMask"])

    def test_registered_spawn_mask_entry_fails_fast_without_leaking_blocked_signals(self):
        runner_code = """
import importlib.util, json, pathlib, signal, sys
script = pathlib.Path(sys.argv[1])
spec = importlib.util.spec_from_file_location("m2_vanilla_matrix_spawn_mask_interrupt", script)
m2 = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m2)
import process_group_registry
original_mask = signal.pthread_sigmask(signal.SIG_BLOCK, set())
real_block = process_group_registry.block_termination_signals
mask_attempts = []
def interrupt_after_mask_application():
    mask_attempts.append(True)
    real_block()
    raise KeyboardInterrupt("injected after registered-spawn mask application")
process_group_registry.block_termination_signals = interrupt_after_mask_application
entered = False
try:
    with process_group_registry.deferred_termination_signals():
        entered = True
except KeyboardInterrupt as error:
    outcome = f"interrupted:{error}"
else:
    outcome = "completed"
observed_mask = signal.pthread_sigmask(signal.SIG_BLOCK, set())
print(json.dumps({
    "outcome": outcome,
    "entered": entered,
    "maskAttempts": len(mask_attempts),
    "maskRestored": observed_mask == original_mask,
    "originalMask": sorted(int(item) for item in original_mask),
    "observedMask": sorted(int(item) for item in observed_mask),
}))
"""
        runner = subprocess.run(
            [sys.executable, "-c", runner_code, str(SCRIPT)],
            capture_output=True,
            text=True,
            timeout=10,
            check=False,
            start_new_session=True,
        )

        self.assertEqual(0, runner.returncode, runner.stderr)
        result = json.loads(runner.stdout)
        self.assertEqual(
            "interrupted:injected after registered-spawn mask application",
            result["outcome"],
        )
        self.assertFalse(result["entered"], "registered spawn continued after interruption")
        self.assertEqual(1, result["maskAttempts"])
        self.assertTrue(result["maskRestored"], result)
        self.assertEqual(result["originalMask"], result["observedMask"])

    def test_pending_sigint_does_not_hide_persistent_nested_cleanup_failure(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            manifest = root / "groups.txt"
            runner_code = """
import importlib.util, os, pathlib, signal, subprocess, sys
script = pathlib.Path(sys.argv[1])
spec = importlib.util.spec_from_file_location("m2_vanilla_matrix_failed_cleanup_interrupt", script)
m2 = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m2)
manifest = pathlib.Path(sys.argv[2])
child = m2.spawn_registered_process_group(
    [sys.executable, "-c", "import signal,time; signal.signal(signal.SIGINT, signal.SIG_IGN); time.sleep(60)"],
    manifest,
    stdout=subprocess.DEVNULL,
    stderr=subprocess.DEVNULL,
)
wrapper = subprocess.Popen(
    [sys.executable, "-c", "import signal,time; signal.signal(signal.SIGINT, signal.SIG_IGN); time.sleep(60)"],
    stdout=subprocess.DEVNULL,
    stderr=subprocess.DEVNULL,
    start_new_session=True,
)
real_terminate = m2.terminate_process_group
def fail_persistent_nested_group(process_group_id, *, grace_seconds=5):
    if process_group_id == child.pid:
        os.kill(os.getpid(), signal.SIGINT)
        raise TimeoutError("injected persistent nested group")
    return real_terminate(process_group_id, grace_seconds=grace_seconds)
m2.terminate_process_group = fail_persistent_nested_group
try:
    try:
        m2.stop_grouped_process(wrapper, 0.05, manifest)
    except KeyboardInterrupt:
        print("interrupt-preempted-cleanup-error")
    except RuntimeError as error:
        print(f"cleanup-error:{error}")
    else:
        print("cleanup-returned-without-error")
finally:
    if wrapper.poll() is None:
        wrapper.kill()
        wrapper.wait(timeout=5)
    if m2.process_group_members(child.pid):
        real_terminate(child.pid, grace_seconds=1)
"""
            runner = subprocess.run(
                [sys.executable, "-c", runner_code, str(SCRIPT), str(manifest)],
                capture_output=True,
                text=True,
                timeout=15,
                check=False,
                start_new_session=True,
            )

            self.assertEqual(0, runner.returncode, runner.stderr)
            self.assertIn("cleanup-error:grouped process cleanup incomplete", runner.stdout)
            self.assertIn("nested process groups remain active", runner.stdout)
            self.assertNotIn("interrupt-preempted-cleanup-error", runner.stdout)

    def test_cleanup_diagnostic_is_flushed_before_distinct_pending_signals(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            manifest = root / "groups.txt"
            runner_code = """
import importlib.util, json, os, pathlib, signal, subprocess, sys
script = pathlib.Path(sys.argv[1])
spec = importlib.util.spec_from_file_location("m2_vanilla_matrix_distinct_interrupts", script)
m2 = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m2)
manifest = pathlib.Path(sys.argv[2])
class RecordingStderr:
    def __init__(self):
        self.parts = []
        self.flush_count = 0
    def write(self, value):
        self.parts.append(value)
        return len(value)
    def flush(self):
        self.flush_count += 1
    def getvalue(self):
        return "".join(self.parts)
stderr = RecordingStderr()
sys.stderr = stderr
signals_observed = []
def record_signal(signum, _frame):
    text = stderr.getvalue()
    signals_observed.append({
        "signal": signum,
        "cleanupReported": "grouped process cleanup incomplete" in text,
        "flushed": stderr.flush_count > 0,
    })
signal.signal(signal.SIGINT, record_signal)
signal.signal(signal.SIGTERM, record_signal)
child = m2.spawn_registered_process_group(
    [sys.executable, "-c", "import signal,time; signal.signal(signal.SIGINT, signal.SIG_IGN); time.sleep(60)"],
    manifest,
    stdout=subprocess.DEVNULL,
    stderr=subprocess.DEVNULL,
)
wrapper = subprocess.Popen(
    [sys.executable, "-c", "import signal,time; signal.signal(signal.SIGINT, signal.SIG_IGN); time.sleep(60)"],
    stdout=subprocess.DEVNULL,
    stderr=subprocess.DEVNULL,
    start_new_session=True,
)
real_terminate = m2.terminate_process_group
def fail_persistent_nested_group(process_group_id, *, grace_seconds=5):
    if process_group_id == child.pid:
        os.kill(os.getpid(), signal.SIGINT)
        os.kill(os.getpid(), signal.SIGTERM)
        raise TimeoutError("injected persistent nested group")
    return real_terminate(process_group_id, grace_seconds=grace_seconds)
m2.terminate_process_group = fail_persistent_nested_group
try:
    try:
        m2.stop_grouped_process(wrapper, 0.05, manifest)
    except RuntimeError as error:
        outcome = str(error)
    else:
        outcome = "cleanup returned without an error"
finally:
    if wrapper.poll() is None:
        wrapper.kill()
        wrapper.wait(timeout=5)
    if m2.process_group_members(child.pid):
        real_terminate(child.pid, grace_seconds=1)
print(json.dumps({"outcome": outcome, "diagnostic": stderr.getvalue(), "signals": signals_observed}))
"""
            runner = subprocess.run(
                [sys.executable, "-c", runner_code, str(SCRIPT), str(manifest)],
                capture_output=True,
                text=True,
                timeout=15,
                check=False,
                start_new_session=True,
            )

            self.assertEqual(0, runner.returncode, runner.stderr)
            result = json.loads(runner.stdout)
            self.assertIn("nested process groups remain active", result["outcome"])
            self.assertIn("nested process groups remain active", result["diagnostic"])
            observed_signal_numbers = {entry["signal"] for entry in result["signals"]}
            self.assertEqual({signal.SIGINT, signal.SIGTERM}, observed_signal_numbers)
            self.assertTrue(
                all(entry["cleanupReported"] and entry["flushed"] for entry in result["signals"]),
                "each distinct pending signal must arrive only after the cleanup diagnosis is flushed",
            )

    def test_registered_spawn_restores_child_termination_mask(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            manifest = root / "groups.txt"
            marker = root / "terminated"
            ready = root / "handler-ready"
            command = [
                sys.executable,
                "-c",
                "import pathlib,signal,sys,time; "
                "signal.signal(signal.SIGTERM, lambda *_: (pathlib.Path(sys.argv[1]).write_text('yes'), sys.exit(0))); "
                "pathlib.Path(sys.argv[2]).write_text('ready'); "
                "time.sleep(30)",
                str(marker),
                str(ready),
            ]
            process = m2.spawn_registered_process_group(
                command,
                manifest,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            try:
                self.assertEqual([process.pid], m2.read_process_groups(manifest))
                deadline = time.monotonic() + 5
                while time.monotonic() < deadline and not ready.is_file():
                    if process.poll() is not None:
                        self.fail("registered child exited before installing its SIGTERM handler")
                    time.sleep(0.01)
                self.assertTrue(ready.is_file(), "registered child never installed its SIGTERM handler")
                os.killpg(process.pid, signal.SIGTERM)
                self.assertEqual(0, process.wait(timeout=5))
                self.assertEqual("yes", marker.read_text(encoding="ascii"))
            finally:
                if process.poll() is None:
                    m2.terminate_process_group(process.pid, grace_seconds=1)

    def test_stale_registered_pid_identity_is_not_treated_as_a_live_group(self):
        with tempfile.TemporaryDirectory() as directory:
            manifest = Path(directory) / "groups.txt"
            process = subprocess.Popen(
                [sys.executable, "-c", "import time; time.sleep(30)"],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                start_new_session=True,
            )
            try:
                start_ticks = m2.process_group_start_ticks(process.pid)
                manifest.write_text(f"{process.pid} {start_ticks + 1}\n", encoding="ascii")
                self.assertEqual([], m2.active_registered_process_groups(manifest))
                self.assertTrue(m2.process_group_members(process.pid))
            finally:
                m2.terminate_process_group(process.pid, grace_seconds=1)
                process.wait(timeout=5)

    def test_m2_run_directory_retention_preserves_active_evidence_and_stays_bounded(self):
        with tempfile.TemporaryDirectory() as directory:
            report_root = Path(directory)
            old_runs = []
            base_time = time.time() - 1000
            for index in range(m2.MAX_M2_RUN_DIRECTORIES + 4):
                run = report_root / f"m2-run-{index:012x}"
                run.mkdir()
                (run / "evidence.log").write_text(str(index), encoding="ascii")
                os.utime(run, (base_time + index, base_time + index))
                old_runs.append(run)

            active_lock = m2.acquire_m2_run_lock(old_runs[0])
            self.assertIsNotNone(active_lock)
            try:
                current_run, current_lock = m2.create_m2_run_directory(report_root)
                try:
                    retained_runs = m2.list_m2_run_directories(report_root)
                    self.assertEqual(m2.MAX_M2_RUN_DIRECTORIES, len(retained_runs))
                    self.assertIn(old_runs[0], retained_runs)
                    self.assertIn(current_run, retained_runs)
                    self.assertFalse(old_runs[1].exists())
                    self.assertTrue((old_runs[0] / "evidence.log").is_file())
                finally:
                    current_lock.close()
            finally:
                active_lock.close()

    def test_run_directory_allocation_fails_when_every_retained_slot_is_active(self):
        with tempfile.TemporaryDirectory() as directory:
            report_root = Path(directory)
            locks = []
            try:
                for index in range(m2.MAX_M2_RUN_DIRECTORIES):
                    run = report_root / f"m2-run-{index:012x}"
                    run.mkdir()
                    active_lock = m2.acquire_m2_run_lock(run)
                    self.assertIsNotNone(active_lock)
                    locks.append(active_lock)
                with self.assertRaisesRegex(RuntimeError, "all .* run directories are active"):
                    m2.create_m2_run_directory(report_root)
                self.assertEqual(
                    m2.MAX_M2_RUN_DIRECTORIES,
                    len(m2.list_m2_run_directories(report_root)),
                )
            finally:
                for active_lock in locks:
                    active_lock.close()

    def test_protocol_probe_requires_all_observed_milestones(self):
        cycle = passing_cycle()

        self.assertTrue(m2.probe_passed(cycle))
        cycle["login"]["compressedPackets"] = 0
        self.assertFalse(m2.probe_passed(cycle))

    def test_protocol_probe_requires_each_fragmentation_profile_and_valid_write_evidence(self):
        cycle = passing_cycle()
        self.assertTrue(m2.probe_passed(cycle))

        cycle["fragmentationProbes"] = cycle["fragmentationProbes"][:1]
        self.assertFalse(m2.probe_passed(cycle))

        cycle = passing_cycle()
        cycle["fragmentationProbes"][0]["login"]["clientWriteFragmentation"]["tcpNoDelay"] = False
        self.assertFalse(m2.probe_passed(cycle))

        cycle = passing_cycle()
        cycle["fragmentationProbes"][0]["login"]["clientWriteFragmentation"]["writeSizesByFrame"][0] = [5]
        self.assertFalse(m2.probe_passed(cycle))

    def test_invalid_packet_probe_requires_expected_outcomes_and_post_fault_login(self):
        cycle = passing_cycle()
        self.assertTrue(m2.invalid_packet_cycle_passed(cycle, candidate="rust"))

        cycle["invalidPacketProbes"]["cases"][0]["serverClosedConnection"] = False
        self.assertFalse(m2.invalid_packet_cycle_passed(cycle, candidate="rust"))

        cycle = passing_cycle()
        cycle["invalidPacketProbes"]["cases"].reverse()
        self.assertFalse(m2.invalid_packet_cycle_passed(cycle, candidate="rust"))

        cycle = passing_cycle()
        cycle["postInvalidPacketHealth"]["login"]["gameJoinPackets"] = 0
        self.assertFalse(m2.invalid_packet_cycle_passed(cycle, candidate="rust"))

    def test_java_compression_mismatch_is_passed_only_after_full_open_observation(self):
        cycle = passing_cycle()
        case = cycle["invalidPacketProbes"]["cases"][3]
        case.update(
            {
                "serverClosedConnection": False,
                "closeSignal": "timeout",
                "observationSeconds": 5.0,
                "responseBytesObserved": 70_000,
            }
        )
        cycle["invalidPacketProbes"]["allRejected"] = False

        self.assertTrue(m2.invalid_packet_cycle_passed(cycle, candidate="java"))
        self.assertFalse(m2.invalid_packet_cycle_passed(cycle, candidate="rust"))

        case["observationSeconds"] = 4.8
        self.assertFalse(m2.invalid_packet_cycle_passed(cycle, candidate="java"))

    def test_three_successful_cycles_get_native_and_java_statuses(self):
        result = m2.compare_protocol_probes(
            [java_passing_cycle() for _ in range(3)],
            [passing_cycle() for _ in range(3)],
        )

        self.assertEqual("PASS_JAVA", result["javaProbeStatus"])
        self.assertEqual("PASS_NATIVE", result["rustProbeStatus"])
        self.assertEqual("PASS_JAVA", result["javaFragmentationProbeStatus"])
        self.assertEqual("PASS_NATIVE", result["rustFragmentationProbeStatus"])
        self.assertEqual("PASS_JAVA", result["javaInvalidPacketProbeStatus"])
        self.assertEqual("PASS_NATIVE", result["rustInvalidPacketProbeStatus"])
        self.assertTrue(result["sameProtocolVersion"])
        self.assertEqual("UNPROVEN; raw packet hashes are diagnostic and do not prove block-state parity", result["terrainParity"])

    def test_missing_cycle_cannot_be_promoted_to_pass(self):
        result = m2.compare_protocol_probes(
            [java_passing_cycle() for _ in range(3)],
            [passing_cycle() for _ in range(2)],
        )

        self.assertEqual("PASS_JAVA", result["javaProbeStatus"])
        self.assertEqual("UNPROVEN", result["rustProbeStatus"])
        self.assertEqual("PASS_JAVA", result["javaFragmentationProbeStatus"])
        self.assertEqual("UNPROVEN", result["rustFragmentationProbeStatus"])
        self.assertEqual("PASS_JAVA", result["javaInvalidPacketProbeStatus"])
        self.assertEqual("UNPROVEN", result["rustInvalidPacketProbeStatus"])

    def test_requested_sigint_is_recorded_as_an_intentional_server_stop(self):
        process = mock.Mock()
        process.pid = 12345
        process.poll.return_value = None
        process.wait.return_value = -signal.SIGINT

        with mock.patch.object(m2.os, "killpg") as kill_group:
            result = m2.stop_rust_server(process, Path("rust-cycle.log"))

        kill_group.assert_called_once_with(process.pid, signal.SIGINT)
        self.assertEqual(
            {
                "requestedSignal": "SIGINT",
                "exitCode": -signal.SIGINT,
                "intentionalSignalExit": True,
            },
            result,
        )

    def test_sigterm_is_converted_into_the_supervised_interrupt_path(self):
        with self.assertRaisesRegex(KeyboardInterrupt, "received SIGTERM"):
            m2.convert_sigterm_to_keyboard_interrupt(signal.SIGTERM, None)

    def test_unrequested_signal_exit_is_still_a_server_failure(self):
        process = mock.Mock()
        process.pid = 12345
        process.poll.return_value = -signal.SIGINT
        process.wait.return_value = -signal.SIGINT

        with mock.patch.object(m2.os, "killpg") as kill_group:
            with self.assertRaisesRegex(RuntimeError, "exited with status -2"):
                m2.stop_rust_server(process, Path("rust-cycle.log"))

        kill_group.assert_not_called()

    def test_headless_client_path_executes_the_official_runner_without_prism(self):
        with tempfile.TemporaryDirectory() as temporary_directory:
            root = Path(temporary_directory)
            report_directory = root / "report"
            report_directory.mkdir()
            temp_directory = root / "tmp"
            temp_directory.mkdir()
            cache_root = root / "cache"
            cache_root.mkdir()
            report_path = report_directory / "rust-real-client-report.json"
            report_path.write_text(
                json.dumps(
                    {
                        "clientConnectionObserved": True,
                        "prismUsed": False,
                        "privateDisplayIsolationVerified": True,
                    }
                ),
                encoding="utf-8",
            )
            process = mock.Mock()
            process.pid = 91234

            def spawn_official_runner(command, **_kwargs):
                manifest = Path(command[command.index("--process-group-manifest") + 1])
                # The runner creates the manifest exclusively before registering children.
                with manifest.open("x", encoding="ascii"):
                    pass
                return process

            with (
                mock.patch.object(
                    m2.subprocess, "Popen", side_effect=spawn_official_runner
                ) as popen,
                mock.patch.object(m2, "wait_for_grouped_process", return_value=0),
            ):
                report = m2.run_headless_real_client_probe(
                    25565,
                    report_directory,
                    Path("/pinned/jdk17"),
                    temp_directory,
                    cache_root,
                    "xwd",
                )

            command = popen.call_args.args[0]
            self.assertEqual(command[2], str(m2.HEADLESS_REAL_CLIENT_RUNNER))
            self.assertNotIn("--run-real-client", command)
            self.assertNotIn("--prism-root", command)
            self.assertNotIn("--prism-instance", command)
            self.assertNotIn("PrismLauncher", " ".join(command))
            self.assertIn("--jdk17-home", command)
            self.assertIn("/pinned/jdk17", command)
            environment = popen.call_args.kwargs["env"]
            self.assertEqual(environment["TMPDIR"], str(temp_directory))
            self.assertFalse(any(key.startswith("RS_FABRIC_") for key in environment))
            self.assertEqual(report["wrapperExitCode"], 0)
            self.assertTrue(report["clientConnectionObserved"])
            self.assertFalse(report["prismUsed"])


if __name__ == "__main__":
    unittest.main()
