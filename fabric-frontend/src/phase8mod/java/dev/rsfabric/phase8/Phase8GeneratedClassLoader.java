package dev.rsfabric.phase8;

final class Phase8GeneratedClassLoader extends ClassLoader {
    Phase8GeneratedClassLoader(ClassLoader parent) {
        super(parent);
    }

    Class<?> define(String className, byte[] bytes) {
        return defineClass(className, bytes, 0, bytes.length);
    }
}
