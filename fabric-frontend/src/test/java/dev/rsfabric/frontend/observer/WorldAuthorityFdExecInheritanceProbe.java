package dev.rsfabric.frontend.observer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** Verifies the native startup agent closes the handed-off world FD across raw fork/exec. */
public final class WorldAuthorityFdExecInheritanceProbe {
    private WorldAuthorityFdExecInheritanceProbe() {}

    public static void main(String[] arguments) throws Exception {
        int descriptor = Integer.parseInt(System.getProperty("rsfabric.test.worldAuthority.fd"));
        int readinessDescriptor = Integer.parseInt(
                System.getProperty("rsfabric.test.worldAuthority.readinessFd"));
        int configDescriptor = Integer.parseInt(
                System.getProperty("rsfabric.test.worldAuthority.configFd"));
        Path authority = Path.of(System.getProperty("rsfabric.test.worldAuthority.root"));
        Path descriptorPath = Path.of("/proc/self/fd", Integer.toString(descriptor));
        if (!Files.isSameFile(authority, descriptorPath)) {
            throw new AssertionError("JVM did not retain the inherited authority descriptor");
        }

        System.load(System.getProperty("rsfabric.test.worldAuthority.execProbe"));
        long childPid = forkAndExecSleep();
        if (childPid <= 0) {
            throw new AssertionError("native fork/exec probe did not return a child PID");
        }
        ProcessHandle child = ProcessHandle.of(childPid)
                .orElseThrow(() -> new AssertionError("exec descendant process handle is unavailable"));
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            Path executable = Path.of("/proc", Long.toString(childPid), "exe");
            while (System.nanoTime() < deadline) {
                if (!child.isAlive()) {
                    throw new AssertionError("exec descendant exited before its descriptor could be checked");
                }
                try {
                    if (Files.isSameFile(Path.of("/usr/bin/sleep"), executable)) {
                        break;
                    }
                } catch (java.io.IOException ignored) {
                    // /proc entries can be transient while fork transitions through execve.
                }
                Thread.sleep(10);
            }
            if (!Files.isSameFile(Path.of("/usr/bin/sleep"), executable)) {
                throw new AssertionError("native descendant did not exec the bounded sleep probe");
            }
            Path inheritedDescriptor = Path.of("/proc", Long.toString(childPid), "fd",
                    Integer.toString(descriptor));
            if (Files.exists(inheritedDescriptor)
                    && Files.isSameFile(authority, inheritedDescriptor)) {
                throw new AssertionError("world authority descriptor leaked through raw fork/exec");
            }
            Path readinessPath = Path.of("/proc/self/fd", Integer.toString(readinessDescriptor));
            Path inheritedReadiness = Path.of("/proc", Long.toString(childPid), "fd",
                    Integer.toString(readinessDescriptor));
            if (Files.isSymbolicLink(inheritedReadiness)
                    && Files.readSymbolicLink(readinessPath)
                            .equals(Files.readSymbolicLink(inheritedReadiness))) {
                throw new AssertionError("authority readiness descriptor leaked through raw fork/exec");
            }
            Path configPath = Path.of("/proc/self/fd", Integer.toString(configDescriptor));
            if (!Files.readString(configPath).equals("sealed loom config")) {
                throw new AssertionError("JVM did not retain the immutable Loom config descriptor");
            }
            Path inheritedConfig = Path.of("/proc", Long.toString(childPid), "fd",
                    Integer.toString(configDescriptor));
            if (Files.isSymbolicLink(inheritedConfig)
                    && Files.readSymbolicLink(configPath)
                            .equals(Files.readSymbolicLink(inheritedConfig))) {
                throw new AssertionError("immutable Loom config descriptor leaked through raw fork/exec");
            }
            System.out.println("RS_FABRIC_WORLD_AUTHORITY_EXEC_DESCENDANT_FDS_CLOSED pid=" + childPid);
        } finally {
            child.destroyForcibly();
            child.onExit().get(5, TimeUnit.SECONDS);
        }
    }

    private static native long forkAndExecSleep();
}
