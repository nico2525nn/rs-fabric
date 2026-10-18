package net.fabricmc.loader.impl.launch.knot;

/** Minimal test loader with the exact binary identity checked by the readiness bridge. */
public final class KnotClassLoader extends ClassLoader {
    public KnotClassLoader() {
        super(ClassLoader.getSystemClassLoader());
    }

    public Class<?> defineKnotClass(String name, byte[] bytes) {
        return defineClass(name, bytes, 0, bytes.length);
    }
}
