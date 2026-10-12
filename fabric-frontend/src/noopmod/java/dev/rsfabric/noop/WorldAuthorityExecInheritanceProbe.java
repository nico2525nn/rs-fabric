package dev.rsfabric.noop;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

/** Test-only Mod probe for world authority descriptor inheritance into native descendants. */
public final class WorldAuthorityExecInheritanceProbe implements PreLaunchEntrypoint {
    private static final String PID_FILE_ENV = "RS_FABRIC_SMOKE_EXEC_DESCENDANT_PID_FILE";
    private static final String NATIVE_PROBE_ENV = "RS_FABRIC_SMOKE_EXEC_PROBE_LIBRARY";

    @Override
    public void onPreLaunch() {
        String pidFileSetting = System.getenv(PID_FILE_ENV);
        if (pidFileSetting == null) {
            return;
        }
        String nativeProbe = System.getenv(NATIVE_PROBE_ENV);
        if (nativeProbe == null || nativeProbe.isBlank()) {
            throw new IllegalStateException("native exec probe library path is required with " + PID_FILE_ENV);
        }

        long childPid;
        try {
            System.load(Path.of(nativeProbe).toAbsolutePath().normalize().toString());
            childPid = forkAndExecSleep();
            Files.writeString(Path.of(pidFileSetting), Long.toString(childPid) + "\n",
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (Exception error) {
            throw new IllegalStateException("could not start the native exec inheritance probe", error);
        }
        if (childPid <= 0) {
            throw new IllegalStateException("native exec probe did not return a child PID");
        }
    }

    private static native long forkAndExecSleep();
}
