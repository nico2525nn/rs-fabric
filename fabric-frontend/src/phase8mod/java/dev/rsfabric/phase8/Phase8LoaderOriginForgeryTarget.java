package dev.rsfabric.phase8;

/** Marker class used to prove a reflectively forged loader origin is rejected before initialization. */
public final class Phase8LoaderOriginForgeryTarget {
    public static final String INITIALIZER_PROPERTY = "rsfabric.phase8.reflectiveLoaderOriginInitializerRan";

    static {
        System.setProperty(INITIALIZER_PROPERTY, "executed");
    }

    private Phase8LoaderOriginForgeryTarget() {}
}
