package com.lastwave.app.shell;

import android.annotation.TargetApi;
import android.app.Activity;
import android.app.AppComponentFactory;
import android.app.Application;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ContentProvider;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Method;

/**
 * Evergreen Android Shell bootstrapper (API 29+).
 *
 * Runs BEFORE Application, ContentProviders, Activities, or Services are loaded.
 * When a signed, verified, read-only hot-swap app payload exists under
 * `<filesDir>/onyx_runtime/active/payload.apk`, returns {@link OnyxPayloadClassLoader}
 * so the entire app (UI, Compose, Hilt, Room, playback, or even a completely
 * different app from a custom GitHub release) boots directly from the hot-swapped
 * payload with ZERO Samsung PackageInstaller prompts.
 *
 * Pure Java with zero Kotlin/AndroidX imports so no library classes are preloaded
 * into the base ClassLoader before the payload ClassLoader takes over.
 */
@TargetApi(Build.VERSION_CODES.P)
public final class OnyxShellComponentFactory extends AppComponentFactory {

    private static final String TAG = "OnyxShellFactory";
    private static final String DEFAULT_APPLICATION_CLASS = "com.lastwave.app.LastWaveApplication";
    private static final String DEFAULT_ACTIVITY_CLASS = "com.lastwave.app.MainShellActivity";

    @Override
    @TargetApi(Build.VERSION_CODES.Q)
    public ClassLoader instantiateClassLoader(ClassLoader cl, ApplicationInfo aInfo) {
        try {
            String payloadApkPath = OnyxShellBridge.initializeForProcess(aInfo);
            if (payloadApkPath != null && !payloadApkPath.isEmpty()) {
                String libSearchPath = buildLibrarySearchPath(payloadApkPath, aInfo);
                Log.i(TAG, "Booting hot-swapped Onyx payload v"
                    + OnyxShellBridge.getActivePayloadVersion() + " from " + payloadApkPath);
                return new OnyxPayloadClassLoader(payloadApkPath, libSearchPath, cl);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Hot-swap bootstrap failed; falling back to bundled Shell", t);
        }
        return super.instantiateClassLoader(cl, aInfo);
    }

    @Override
    public Application instantiateApplication(ClassLoader cl, String className)
        throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        String resolved = className;
        if (OnyxShellBridge.isPayloadActive() && DEFAULT_APPLICATION_CLASS.equals(className)) {
            String customApp = OnyxShellBridge.getActiveEntryApplication();
            if (customApp != null && !customApp.isEmpty()) {
                resolved = customApp;
            }
        }
        try {
            return unwrapCompat(super.instantiateApplication(cl, resolved));
        } catch (ClassNotFoundException e) {
            if (OnyxShellBridge.isPayloadActive() && !DEFAULT_APPLICATION_CLASS.equals(resolved)) {
                return unwrapCompat(super.instantiateApplication(cl, className));
            }
            throw e;
        }
    }

    @Override
    public Activity instantiateActivity(ClassLoader cl, String className, Intent intent)
        throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        String resolved = className;
        if (OnyxShellBridge.isPayloadActive() && DEFAULT_ACTIVITY_CLASS.equals(className)) {
            String customAct = OnyxShellBridge.getActiveEntryActivity();
            if (customAct != null && !customAct.isEmpty()) {
                resolved = customAct;
            }
        }
        try {
            return unwrapCompat(super.instantiateActivity(cl, resolved, intent));
        } catch (ClassNotFoundException e) {
            if (OnyxShellBridge.isPayloadActive() && !DEFAULT_ACTIVITY_CLASS.equals(resolved)) {
                return unwrapCompat(super.instantiateActivity(cl, className, intent));
            }
            throw e;
        }
    }

    @Override
    public Service instantiateService(ClassLoader cl, String className, Intent intent)
        throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        return unwrapCompat(super.instantiateService(cl, className, intent));
    }

    @Override
    public BroadcastReceiver instantiateReceiver(ClassLoader cl, String className, Intent intent)
        throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        return unwrapCompat(super.instantiateReceiver(cl, className, intent));
    }

    @Override
    public ContentProvider instantiateProvider(ClassLoader cl, String className)
        throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        return unwrapCompat(super.instantiateProvider(cl, className));
    }

    private static String buildLibrarySearchPath(String payloadApkPath, ApplicationInfo aInfo) {
        StringBuilder sb = new StringBuilder();
        String primaryAbi = null;
        if (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0) {
            primaryAbi = Build.SUPPORTED_ABIS[0];
        }
        if (primaryAbi != null && !primaryAbi.isEmpty()) {
            sb.append(payloadApkPath).append("!/lib/").append(primaryAbi);
        }
        if (aInfo != null && aInfo.nativeLibraryDir != null && !aInfo.nativeLibraryDir.isEmpty()) {
            if (sb.length() > 0) sb.append(File.pathSeparator);
            sb.append(aInfo.nativeLibraryDir);
        }
        return sb.toString();
    }

    /**
     * Preserves androidx.core.app.CoreComponentFactory's CompatWrapped behavior
     * reflectively without importing androidx.* into the base ClassLoader.
     */
    @SuppressWarnings("unchecked")
    private static <T> T unwrapCompat(T obj) {
        if (obj == null) return null;
        try {
            Class<?>[] interfaces = obj.getClass().getInterfaces();
            for (Class<?> iface : interfaces) {
                if ("androidx.core.app.CoreComponentFactory$CompatWrapped".equals(iface.getName())) {
                    Method getWrapper = iface.getMethod("getWrapper");
                    Object wrapped = getWrapper.invoke(obj);
                    if (wrapped != null) {
                        return (T) wrapped;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return obj;
    }
}
