"""Unit tests for scripts/m3_os_fault_shim.c, the LD_PRELOAD OS write-fault shim.

The shim is exercised through real libc calls: CPython's os.* functions and a
small JDK FileChannel / Files.move program (skipped when no JDK is available).
"""

import errno
import os
import shutil
import signal
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent
SHIM_SOURCE = SCRIPTS / "m3_os_fault_shim.c"
ENV_PREFIX = "RS_FABRIC_OS_FAULT_"
INVALID_EXIT = 78


def compile_shim(directory):
    compiler = shutil.which(os.environ.get("CC", "cc"))
    if compiler is None:
        raise unittest.SkipTest("no C compiler available for the M3 OS fault shim")
    shim = Path(directory) / "m3_os_fault_shim.so"
    command = [
        compiler,
        "-std=c11",
        "-Wall",
        "-Wextra",
        "-Werror",
        "-Wno-unused-parameter",
        "-fPIC",
        "-shared",
        "-O2",
        "-o",
        str(shim),
        str(SHIM_SOURCE),
        "-ldl",
    ]
    result = subprocess.run(command, capture_output=True, text=True, timeout=120)
    if result.returncode != 0:
        raise RuntimeError(f"shim failed to compile:\n{result.stderr}")
    return shim


class ShimHarness:
    """Runs small Python or Java programs under the shim with a fresh config."""

    def __init__(self, directory):
        self.directory = Path(directory)
        self.shim = compile_shim(self.directory)
        self.state = self.directory / "state.bin"
        self.trace = self.directory / "trace.log"

    def environment(self, pattern, **options):
        environment = {
            key: value
            for key, value in os.environ.items()
            if not key.startswith(ENV_PREFIX) and key != "LD_PRELOAD"
        }
        environment["LD_PRELOAD"] = str(self.shim)
        environment["RS_FABRIC_OS_FAULT_PATTERN"] = pattern
        environment["RS_FABRIC_OS_FAULT_STATE"] = str(self.state)
        environment["RS_FABRIC_OS_FAULT_TRACE"] = str(self.trace)
        for name, value in options.items():
            environment[ENV_PREFIX + name.upper()] = str(value)
        return environment

    def python(self, code, environment, cwd=None):
        return subprocess.run(
            [sys.executable, "-I", "-c", code],
            env=environment,
            cwd=cwd or self.directory,
            capture_output=True,
            text=True,
            timeout=120,
        )

    def trace_lines(self):
        if not self.trace.exists():
            return []
        return self.trace.read_text().splitlines()


PROBE_WRITES = r"""
import errno, os, sys
target = sys.argv[1]
outcomes = []
for index in range(int(sys.argv[2])):
    fd = os.open(target, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
    try:
        os.write(fd, b"%d\n" % index)
        outcomes.append("ok")
    except OSError as error:
        outcomes.append(errno.errorcode.get(error.errno, str(error.errno)))
    finally:
        os.close(fd)
print("OUTCOMES " + ",".join(outcomes))
"""


class M3OsFaultShimTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls._directory = tempfile.TemporaryDirectory(prefix="m3-os-fault-shim-")
        cls.harness_directory = Path(cls._directory.name)

    @classmethod
    def tearDownClass(cls):
        cls._directory.cleanup()

    def fresh(self, name):
        directory = self.harness_directory / name
        directory.mkdir()
        return ShimHarness(directory), directory

    def test_inactive_without_pattern_is_a_no_op(self):
        harness, directory = self.fresh("inactive")
        environment = harness.environment("unused")
        environment.pop("RS_FABRIC_OS_FAULT_PATTERN")
        target = directory / "region.mca"
        result = subprocess.run(
            [sys.executable, "-I", "-c", PROBE_WRITES, str(target), "3"],
            env=environment,
            capture_output=True,
            text=True,
            timeout=120,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("OUTCOMES ok,ok,ok", result.stdout)
        self.assertNotIn("RS_FABRIC_OS_FAULT_SHIM_ACTIVE", result.stderr)
        self.assertFalse(harness.trace.exists())

    def test_enospc_on_first_matching_write_then_later_writes_succeed(self):
        harness, directory = self.fresh("enospc-first")
        region = directory / "region" / "r.0.0.mca"
        region.parent.mkdir()
        environment = harness.environment(f"{directory}/region/*.mca", ops="write", kind="enospc", nth=1)
        result = subprocess.run(
            [sys.executable, "-I", "-c", PROBE_WRITES, str(region), "3"],
            env=environment,
            capture_output=True,
            text=True,
            timeout=120,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("OUTCOMES ENOSPC,ok,ok", result.stdout)
        self.assertIn("RS_FABRIC_OS_FAULT_SHIM_INJECTED", result.stderr)
        self.assertEqual(region.read_text(), "1\n2\n")

    def test_nth_matching_write_is_the_only_failure_and_non_matching_paths_are_untouched(self):
        harness, directory = self.fresh("nth-and-nonmatching")
        matching = directory / "playerdata" / "uuid.dat"
        other = directory / "other.dat"
        matching.parent.mkdir()
        environment = harness.environment(f"{directory}/playerdata/*", ops="write", kind="eio", nth=2)
        result = subprocess.run(
            [
                sys.executable,
                "-I",
                "-c",
                PROBE_WRITES
                + "\nother = os.open(sys.argv[3], os.O_WRONLY | os.O_CREAT, 0o600)\n"
                + "os.write(other, b'free')\nos.close(other)\n",
                str(matching),
                "3",
                str(other),
            ],
            env=environment,
            capture_output=True,
            text=True,
            timeout=120,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("OUTCOMES ok,EIO,ok", result.stdout)
        self.assertEqual(other.read_text(), "free")
        self.assertEqual(len(harness.trace_lines()), 3)

    def test_eacces_on_write_intent_open_and_read_only_open_is_not_counted(self):
        harness, directory = self.fresh("eacces-open")
        staging = directory / "data" / "world.dat.pending-1.tmp"
        staging.parent.mkdir()
        staging.write_text("seed")
        environment = harness.environment(f"{directory}/data/*", ops="open", kind="eacces", nth=1)
        code = (
            "import os, sys\n"
            "read_fd = os.open(sys.argv[1], os.O_RDONLY)\n"
            "os.close(read_fd)\n"
            "try:\n"
            "    os.open(sys.argv[2], os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)\n"
            "    print('OPEN ok')\n"
            "except OSError as error:\n"
            "    print('OPEN', __import__('errno').errorcode[error.errno])\n"
        )
        result = subprocess.run(
            [sys.executable, "-I", "-c", code, str(staging), str(staging.with_name("world.dat.pending-2.tmp"))],
            env=environment,
            capture_output=True,
            text=True,
            timeout=120,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("OPEN EACCES", result.stdout)
        self.assertFalse(staging.with_name("world.dat.pending-2.tmp").exists())
        lines = harness.trace_lines()
        self.assertEqual(len(lines), 1)
        self.assertIn("op=open", lines[0])
        self.assertIn("action=eacces", lines[0])

    def test_fsync_and_fdatasync_are_faulted_as_the_fsync_operation(self):
        harness, directory = self.fresh("fsync")
        region = directory / "region" / "r.1.1.mca"
        region.parent.mkdir()
        region.write_text("durable")
        environment = harness.environment(f"{directory}/region/*", ops="fsync", kind="enospc", nth=1)
        code = (
            "import errno, os, sys\n"
            "fd = os.open(sys.argv[1], os.O_WRONLY)\n"
            "try:\n"
            "    os.fsync(fd)\n"
            "    print('FSYNC ok')\n"
            "except OSError as error:\n"
            "    print('FSYNC', errno.errorcode[error.errno])\n"
            "try:\n"
            "    os.fdatasync(fd)\n"
            "    print('FDATASYNC ok')\n"
            "except OSError as error:\n"
            "    print('FDATASYNC', errno.errorcode[error.errno])\n"
            "os.close(fd)\n"
        )
        result = subprocess.run(
            [sys.executable, "-I", "-c", code, str(region)],
            env=environment,
            capture_output=True,
            text=True,
            timeout=120,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("FSYNC ENOSPC", result.stdout)
        self.assertIn("FDATASYNC ok", result.stdout)

    def test_rename_fault_on_staging_to_canonical_counts_once_and_keeps_both_names(self):
        harness, directory = self.fresh("rename")
        data = directory / "data"
        data.mkdir()
        staging = data / "rsfabric_m3_world_commit.dat.pending-x.tmp"
        canonical = data / "rsfabric_m3_world_commit.dat"
        staging.write_text("candidate")
        canonical.write_text("previous")
        environment = harness.environment(f"{directory}/data/*", ops="rename", kind="eacces", nth=1)
        code = (
            "import errno, os, sys\n"
            "try:\n"
            "    os.rename(sys.argv[1], sys.argv[2])\n"
            "    print('RENAME ok')\n"
            "except OSError as error:\n"
            "    print('RENAME', errno.errorcode[error.errno])\n"
        )
        result = subprocess.run(
            [sys.executable, "-I", "-c", code, str(staging), str(canonical)],
            env=environment,
            capture_output=True,
            text=True,
            timeout=120,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("RENAME EACCES", result.stdout)
        self.assertEqual(staging.read_text(), "candidate")
        self.assertEqual(canonical.read_text(), "previous")
        lines = harness.trace_lines()
        self.assertEqual(len(lines), 1, lines)
        self.assertIn("op=rename", lines[0])

    def test_sigkill_at_the_nth_write_never_performs_that_write(self):
        harness, directory = self.fresh("sigkill")
        region = directory / "region" / "r.2.2.mca"
        region.parent.mkdir()
        environment = harness.environment(f"{directory}/region/*", ops="write", kind="sigkill", nth=2)
        result = subprocess.run(
            [sys.executable, "-I", "-c", PROBE_WRITES, str(region), "5"],
            env=environment,
            capture_output=True,
            text=True,
            timeout=120,
        )
        self.assertEqual(result.returncode, -signal.SIGKILL, result.stderr)
        self.assertEqual(region.read_text(), "0\n")
        self.assertIn("RS_FABRIC_OS_FAULT_SHIM_SIGKILL", result.stderr)

    def test_count_mode_traces_every_matching_call_without_faulting(self):
        harness, directory = self.fresh("count")
        region = directory / "region" / "r.3.3.mca"
        region.parent.mkdir()
        environment = harness.environment(f"{directory}/region/*", ops="all", kind="count")
        result = subprocess.run(
            [sys.executable, "-I", "-c", PROBE_WRITES, str(region), "4"],
            env=environment,
            capture_output=True,
            text=True,
            timeout=120,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("OUTCOMES ok,ok,ok,ok", result.stdout)
        lines = harness.trace_lines()
        # Four opens (write-intent) and four writes match.
        self.assertEqual(sum("op=open" in line for line in lines), 4, lines)
        self.assertEqual(sum("op=write" in line for line in lines), 4, lines)
        self.assertTrue(all("action=pass" in line for line in lines), lines)
        indices = [int(line.split("index=")[1].split()[0]) for line in lines]
        self.assertEqual(indices, list(range(1, len(lines) + 1)))

    def test_counter_is_shared_across_processes_so_a_child_can_take_the_nth_call(self):
        harness, directory = self.fresh("cross-process")
        region = directory / "region" / "r.4.4.mca"
        region.parent.mkdir()
        environment = harness.environment(f"{directory}/region/*", ops="write", kind="eio", nth=2)
        parent_child = (
            "import os, subprocess, sys\n"
            "fd = os.open(sys.argv[1], os.O_WRONLY | os.O_CREAT, 0o600)\n"
            "os.write(fd, b'parent\\n')\n"
            "os.close(fd)\n"
            "child = subprocess.run([sys.executable, '-I', '-c', sys.argv[2], sys.argv[1], '1'],"
            " capture_output=True, text=True)\n"
            "print('CHILD ' + child.stdout.strip())\n"
        )
        result = subprocess.run(
            [sys.executable, "-I", "-c", parent_child, str(region), PROBE_WRITES],
            env=environment,
            capture_output=True,
            text=True,
            timeout=120,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("CHILD OUTCOMES EIO", result.stdout)
        self.assertEqual(region.read_text(), "parent\n")

    def test_scope_from_fails_the_nth_and_every_later_matching_call(self):
        harness, directory = self.fresh("scope-from")
        region = directory / "region" / "r.5.5.mca"
        region.parent.mkdir()
        environment = harness.environment(
            f"{directory}/region/*", ops="write", kind="enospc", nth=2, scope="from"
        )
        result = subprocess.run(
            [sys.executable, "-I", "-c", PROBE_WRITES, str(region), "4"],
            env=environment,
            capture_output=True,
            text=True,
            timeout=120,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("OUTCOMES ok,ENOSPC,ENOSPC,ENOSPC", result.stdout)

    def test_relative_openat_is_resolved_against_its_directory_descriptor(self):
        harness, directory = self.fresh("openat-dirfd")
        region = directory / "region"
        region.mkdir()
        environment = harness.environment(f"{directory}/region/*", ops="open", kind="enospc", nth=1)
        code = (
            "import errno, os, sys\n"
            "dir_fd = os.open(sys.argv[1], os.O_RDONLY)\n"
            "try:\n"
            "    os.open('r.6.6.mca', os.O_WRONLY | os.O_CREAT, 0o600, dir_fd=dir_fd)\n"
            "    print('OPENAT ok')\n"
            "except OSError as error:\n"
            "    print('OPENAT', errno.errorcode[error.errno])\n"
        )
        result = subprocess.run(
            [sys.executable, "-I", "-c", code, str(region)],
            env=environment,
            capture_output=True,
            text=True,
            timeout=120,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("OPENAT ENOSPC", result.stdout)
        self.assertFalse((region / "r.6.6.mca").exists())

    def test_leading_star_glob_pattern_matches_absolute_paths(self):
        harness, directory = self.fresh("leading-star")
        region = directory / "world" / "region" / "r.7.7.mca"
        region.parent.mkdir(parents=True)
        environment = harness.environment("*/world/region/r.*.mca", ops="write", kind="eio", nth=1)
        result = subprocess.run(
            [sys.executable, "-I", "-c", PROBE_WRITES, str(region), "2"],
            env=environment,
            capture_output=True,
            text=True,
            timeout=120,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("OUTCOMES EIO,ok", result.stdout)

    def test_invalid_configuration_fails_closed_with_exit_78(self):
        harness, directory = self.fresh("invalid")
        base = harness.environment(f"{directory}/region/*")
        invalid_cases = {
            "unknown-kind": {"RS_FABRIC_OS_FAULT_KIND": "enomem"},
            "zero-nth": {"RS_FABRIC_OS_FAULT_NTH": "0"},
            "bad-ops": {"RS_FABRIC_OS_FAULT_OPS": "write,unlink"},
            "bad-scope": {"RS_FABRIC_OS_FAULT_SCOPE": "always"},
            "relative-pattern": {"RS_FABRIC_OS_FAULT_PATTERN": "region/*"},
            "missing-state": {"RS_FABRIC_OS_FAULT_STATE": ""},
        }
        for name, overrides in invalid_cases.items():
            with self.subTest(name):
                environment = dict(base)
                environment.update(overrides)
                if name == "missing-state":
                    environment.pop("RS_FABRIC_OS_FAULT_STATE")
                result = harness.python("print('should not run')", environment)
                self.assertEqual(result.returncode, INVALID_EXIT, result.stderr)
                self.assertNotIn("should not run", result.stdout)
                self.assertIn("RS_FABRIC_OS_FAULT_SHIM_CONFIG_INVALID", result.stderr)

    def test_jdk_file_channel_and_atomic_move_are_intercepted(self):
        java = shutil.which("java")
        if java is None:
            self.skipTest("no java launcher available for the JDK interception check")
        harness, directory = self.fresh("jdk")
        data = directory / "data"
        data.mkdir()
        program = directory / "ParticipantPublish.java"
        program.write_text(JDK_PARTICIPANT_PUBLISH)
        canonical = data / "rsfabric_m3_world_commit.dat"
        canonical.write_bytes(b"previous")

        def run(ops, kind):
            environment = harness.environment(f"{data}/*", ops=ops, kind=kind, nth=1)
            return subprocess.run(
                [java, str(program), str(data), "candidate-bytes"],
                env=environment,
                capture_output=True,
                text=True,
                timeout=300,
            )

        for ops, kind, expected in (
            ("write", "enospc", "WRITE IOException"),
            ("fsync", "eio", "FORCE IOException"),
            ("rename", "eacces", "MOVE IOException"),
        ):
            with self.subTest(ops=ops, kind=kind):
                canonical.write_bytes(b"previous")
                for stale in data.glob("*.pending-*.tmp"):
                    stale.unlink()
                if harness.trace.exists():
                    harness.trace.unlink()
                if harness.state.exists():
                    harness.state.unlink()
                result = run(ops, kind)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn(expected, result.stdout)
                self.assertEqual(canonical.read_bytes(), b"previous", "canonical must keep the prior state")
                self.assertTrue(harness.trace_lines(), "the shim must trace the staging operation")

        for stale in data.glob("*.pending-*.tmp"):
            stale.unlink()
        if harness.state.exists():
            harness.state.unlink()
        result = run("all", "count")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("MOVE ok", result.stdout)
        self.assertEqual(canonical.read_bytes(), b"candidate-bytes")
        ops_seen = {line.split("op=")[1].split()[0] for line in harness.trace_lines()}
        self.assertTrue({"open", "write", "fsync", "rename"} <= ops_seen, ops_seen)


JDK_PARTICIPANT_PUBLISH = r"""
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

public final class ParticipantPublish {
    public static void main(String[] args) throws Exception {
        Path data = Path.of(args[0]);
        byte[] candidate = args[1].getBytes("UTF-8");
        Path canonical = data.resolve("rsfabric_m3_world_commit.dat");
        Path staging = canonical.resolveSibling(canonical.getFileName() + ".pending-" + UUID.randomUUID() + ".tmp");
        try (FileChannel channel = FileChannel.open(staging, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer contents = ByteBuffer.wrap(candidate);
            try {
                while (contents.hasRemaining()) {
                    channel.write(contents);
                }
                System.out.println("WRITE ok");
            } catch (java.io.IOException error) {
                System.out.println("WRITE IOException");
                Files.deleteIfExists(staging);
                return;
            }
            try {
                channel.force(true);
                System.out.println("FORCE ok");
            } catch (java.io.IOException error) {
                System.out.println("FORCE IOException");
                channel.close();
                Files.deleteIfExists(staging);
                return;
            }
        }
        try {
            Files.move(staging, canonical, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            System.out.println("MOVE ok");
        } catch (java.io.IOException error) {
            System.out.println("MOVE IOException");
            Files.deleteIfExists(staging);
        }
    }
}
"""


if __name__ == "__main__":
    unittest.main()
