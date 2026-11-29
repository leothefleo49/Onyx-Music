package com.lastwave.app.shell;

import dalvik.system.PathClassLoader;

import java.net.URL;

/**
 * Payload-first ClassLoader used by the evergreen Onyx Shell.
 *
 * Implements DelegateLast semantics on top of public {@link PathClassLoader}:
 *  1. Already-loaded classes return immediately.
 *  2. Android bootclasspath classes (via {@code Object.class.getClassLoader()}) resolve
 *     first so framework classes never conflict.
 *  3. The tiny pure-Java {@code com.lastwave.app.shell.*} bridge package delegates
 *     parent-first so Shell and Payload share one consistent bridge class identity.
 *  4. Every app class (Application, Activities, Compose UI, Hilt, Room, Media3, Kotlin,
 *     AndroidX, or an entirely different app) loads from the signed read-only hot-swap
 *     payload APK FIRST via {@link #findClass(String)}.
 *  5. Falls back to the bundled Shell ClassLoader only if a class isn't in the payload.
 */
public final class OnyxPayloadClassLoader extends PathClassLoader {

    private static final String SHELL_BRIDGE_PREFIX = "com.lastwave.app.shell.";

    public OnyxPayloadClassLoader(
        String dexPath,
        String librarySearchPath,
        ClassLoader parent
    ) {
        super(dexPath, librarySearchPath, parent);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (name == null) {
            throw new ClassNotFoundException("null");
        }
        // 1. Check already loaded in this ClassLoader.
        Class<?> loaded = findLoadedClass(name);
        if (loaded != null) {
            return loaded;
        }

        // 2. Always check BootClassLoader first so core Java/Android classes stay canonical.
        try {
            ClassLoader boot = Object.class.getClassLoader();
            if (boot != null) {
                return boot.loadClass(name);
            }
        } catch (ClassNotFoundException ignored) {
        }

        // 3. Keep Shell <-> Payload bridge package shared from the Shell parent ClassLoader.
        if (name.startsWith(SHELL_BRIDGE_PREFIX)) {
            ClassLoader parent = getParent();
            if (parent != null) {
                return parent.loadClass(name);
            }
        }

        // 4. Payload-first lookup: load updated app/UI/Kotlin/AndroidX/Hilt classes from payload.apk.
        try {
            Class<?> found = findClass(name);
            if (resolve) {
                resolveClass(found);
            }
            return found;
        } catch (ClassNotFoundException ignored) {
        }

        // 5. Fallback to bundled Shell parent ClassLoader.
        ClassLoader parent = getParent();
        if (parent != null) {
            return parent.loadClass(name);
        }
        throw new ClassNotFoundException(name);
    }

    @Override
    public URL getResource(String name) {
        // Payload-first resource lookup (matches DelegateLastClassLoader).
        ClassLoader boot = Object.class.getClassLoader();
        URL url = boot != null ? boot.getResource(name) : null;
        if (url != null) return url;
        url = findResource(name);
        if (url != null) return url;
        ClassLoader parent = getParent();
        return parent != null ? parent.getResource(name) : null;
    }
}
