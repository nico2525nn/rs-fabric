package dev.rsfabric.frontend;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import net.minecraft.server.dedicated.MinecraftDedicatedServer;
import net.minecraft.util.WorldSavePath;

/**
 * A server whose thread and stop state the test sets. Like the other tests, it is allocated without its
 * constructor. execute() follows the vanilla contract: it queues off-thread work on a running server and runs
 * it inline when the server is stopped.
 */
final class M3OffThreadTestServer extends MinecraftDedicatedServer {
    /** Never invoked: instances come from Unsafe.allocateInstance, which runs no constructor. */
    private M3OffThreadTestServer() {
        super(null, null, null, null, null, null, null, null);
    }

    boolean fakeOnThread;
    boolean fakeStopped;
    Path fakeSavePath;
    List<Runnable> queued;
    int executeCalls;
    int stopCalls;
    boolean refusalRecordedBeforeHop;

    static M3OffThreadTestServer allocate(Path savePath, boolean stopped) throws ReflectiveOperationException {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field singleton = unsafeClass.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        Object unsafe = singleton.get(null);
        M3OffThreadTestServer server = (M3OffThreadTestServer) unsafeClass
                .getMethod("allocateInstance", Class.class)
                .invoke(unsafe, M3OffThreadTestServer.class);
        server.fakeSavePath = savePath;
        server.fakeStopped = stopped;
        server.queued = new ArrayList<>();
        return server;
    }

    @Override
    public boolean isOnThread() {
        return fakeOnThread;
    }

    @Override
    public boolean isStopped() {
        return fakeStopped;
    }

    @Override
    public void execute(Runnable task) {
        executeCalls++;
        refusalRecordedBeforeHop = dev.rsfabric.bridge.Phase4NativeEventBridge.m3RefusedStopFailurePending();
        if (fakeStopped) {
            task.run();
        } else {
            queued.add(task);
        }
    }

    @Override
    public void stop(boolean waitForShutdown) {
        stopCalls++;
    }

    @Override
    public Path getSavePath(WorldSavePath worldSavePath) {
        return fakeSavePath;
    }
}
