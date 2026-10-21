package dev.rsfabric.frontend;

/** Enforces one M3 input batch's single server-tick/world-phase lifecycle. */
final class M3TickPhaseState {
    enum WorldTickAction {
        IGNORE,
        APPLY,
        REJECT
    }

    private enum Phase {
        EMPTY,
        STAGED,
        STARTED,
        APPLYING,
        APPLIED,
        ENDED,
        FAILED
    }

    private Object server;
    private Object targetWorld;
    private long sequence;
    private Phase phase = Phase.EMPTY;

    boolean stage(Object expectedServer, Object expectedWorld, long tickSequence) {
        if (phase != Phase.EMPTY || expectedServer == null || expectedWorld == null || tickSequence <= 0) {
            return false;
        }
        server = expectedServer;
        targetWorld = expectedWorld;
        sequence = tickSequence;
        phase = Phase.STAGED;
        return true;
    }

    boolean startServerTick(Object currentServer) {
        if (server != currentServer || phase != Phase.STAGED) {
            return false;
        }
        phase = Phase.STARTED;
        return true;
    }

    WorldTickAction beginWorldTick(Object currentServer, Object currentWorld) {
        if (server != currentServer || currentWorld == null) {
            return WorldTickAction.REJECT;
        }
        if (currentWorld != targetWorld) {
            return phase == Phase.STARTED || phase == Phase.APPLIED
                    ? WorldTickAction.IGNORE
                    : WorldTickAction.REJECT;
        }
        if (phase != Phase.STARTED) {
            return WorldTickAction.REJECT;
        }
        phase = Phase.APPLYING;
        return WorldTickAction.APPLY;
    }

    boolean finishWorldTick(Object currentServer, Object currentWorld, boolean applied) {
        if (server != currentServer || targetWorld != currentWorld || phase != Phase.APPLYING) {
            phase = Phase.FAILED;
            return false;
        }
        phase = applied ? Phase.APPLIED : Phase.FAILED;
        return applied;
    }

    boolean endServerTick(Object currentServer) {
        if (server != currentServer || phase != Phase.APPLIED) {
            phase = Phase.FAILED;
            return false;
        }
        phase = Phase.ENDED;
        return true;
    }

    void fail() {
        phase = Phase.FAILED;
    }

    boolean complete(Object currentServer) {
        boolean completed = server == currentServer && phase == Phase.ENDED;
        clear();
        return completed;
    }

    long sequence() {
        return sequence;
    }

    void clear() {
        server = null;
        targetWorld = null;
        sequence = 0;
        phase = Phase.EMPTY;
    }
}
