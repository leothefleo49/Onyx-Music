package com.lastwave.app.shell;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Build;
import android.system.Os;
import android.util.DisplayMetrics;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Pure-Java evergreen Shell ↔ Hot-Swap App Payload bridge.
 *
 * Intentionally has ZERO Kotlin stdlib and ZERO AndroidX dependencies so that
 * loading it during {@link OnyxShellComponentFactory#instantiateClassLoader}
 * never preloads Kotlin/AndroidX into the Shell's base ClassLoader.
 *
 * Disk layout under `<filesDir>/onyx_runtime/`:
 *   active/payload.apk       Currently active signed read-only (0444) app payload
 *   active/meta.properties   Version, SHA-256, entry classes, source feed
 *   previous/payload.apk     Previous known-good payload for automatic/manual rollback
 *   previous/meta.properties Previous payload metadata
 *   staging/payload.apk      Downloaded & verified payload awaiting pause/restart
 *   staging/meta.properties  Staged metadata (`promote_on_boot=true|false`)
 *   boot_state.properties    Boot-health watchdog (`active_sha256`, `attempts`, `healthy`)
 *   quarantined.txt          SHA-256 hashes of payloads that failed to boot twice
 */
public final class OnyxShellBridge {

    private static final String TAG = "OnyxShellBridge";
    public static final int CURRENT_SHELL_API_VERSION = 2;
    public static final int MAX_BOOT_ATTEMPTS = 2;

    private static final String RUNTIME_DIR_NAME = "onyx_runtime";
    private static final String ACTIVE_DIR = "active";
    private static final String PREVIOUS_DIR = "previous";
    private static final String STAGING_DIR = "staging";
    private static final String PAYLOAD_FILE_NAME = "payload.apk";
    private static final String META_FILE_NAME = "meta.properties";
    private static final String BOOT_STATE_FILE_NAME = "boot_state.properties";
    private static final String QUARANTINE_FILE_NAME = "quarantined.txt";

    private static final String KEY_VERSION = "version";
    private static final String KEY_SHA256 = "sha256";
    private static final String KEY_FEED = "feed";
    private static final String KEY_INSTALLED_AT = "installed_at_ms";
    private static final String KEY_ENTRY_APP = "entry_application";
    private static final String KEY_ENTRY_ACTIVITY = "entry_activity";
    private static final String KEY_PROMOTE_ON_BOOT = "promote_on_boot";

    private static final String KEY_BOOT_SHA = "active_sha256";
    private static final String KEY_BOOT_ATTEMPTS = "attempts";
    private static final String KEY_BOOT_HEALTHY = "healthy";
    private static final String KEY_BOOT_LAST_ERROR = "last_error";

    private static final Object LOCK = new Object();

    private static volatile File runtimeRootDir;
    private static volatile String shellPackageName = "";
    private static volatile String shellApkPath = "";
    private static volatile boolean payloadActive = false;
    private static volatile String activePayloadPath = "";
    private static volatile String activePayloadVersion = "";
    private static volatile String activePayloadSha256 = "";
    private static volatile String activePayloadFeed = "";
    private static volatile String activeEntryApplication = "";
    private static volatile String activeEntryActivity = "";
    private static volatile String lastRollbackReason = "";
    private static volatile boolean bootMarkedHealthy = false;

    private static volatile Resources shellBaseResources;
    private static volatile Resources cachedPayloadResources;
    private static volatile String cachedPayloadResourcesPath = "";

    private OnyxShellBridge() {
    }

    public static final class VerificationResult {
        public final boolean valid;
        public final String sha256;
        public final String signerSha256;
        public final String entryApplication;
        public final String entryActivity;
        public final String reason;

        public VerificationResult(
            boolean valid,
            String sha256,
            String signerSha256,
            String entryApplication,
            String entryActivity,
            String reason
        ) {
            this.valid = valid;
            this.sha256 = sha256 != null ? sha256 : "";
            this.signerSha256 = signerSha256 != null ? signerSha256 : "";
            this.entryApplication = entryApplication != null ? entryApplication : "";
            this.entryActivity = entryActivity != null ? entryActivity : "";
            this.reason = reason != null ? reason : "";
        }
    }

    public static final class RuntimeStatus {
        public final int shellApiVersion;
        public final boolean isPayloadActive;
        public final String activePayloadVersion;
        public final String activePayloadSha256;
        public final String activePayloadFeed;
        public final boolean hasPreviousPayload;
        public final String previousPayloadVersion;
        public final boolean hasStagedPayload;
        public final String stagedPayloadVersion;
        public final String lastRollbackReason;

        public RuntimeStatus(
            int shellApiVersion,
            boolean isPayloadActive,
            String activePayloadVersion,
            String activePayloadSha256,
            String activePayloadFeed,
            boolean hasPreviousPayload,
            String previousPayloadVersion,
            boolean hasStagedPayload,
            String stagedPayloadVersion,
            String lastRollbackReason
        ) {
            this.shellApiVersion = shellApiVersion;
            this.isPayloadActive = isPayloadActive;
            this.activePayloadVersion = activePayloadVersion;
            this.activePayloadSha256 = activePayloadSha256;
            this.activePayloadFeed = activePayloadFeed;
            this.hasPreviousPayload = hasPreviousPayload;
            this.previousPayloadVersion = previousPayloadVersion;
            this.hasStagedPayload = hasStagedPayload;
            this.stagedPayloadVersion = stagedPayloadVersion;
            this.lastRollbackReason = lastRollbackReason;
        }
    }

    /**
     * Invoked at the very start of process creation inside
     * {@link OnyxShellComponentFactory#instantiateClassLoader}.
     *
     * Returns the absolute path of the active read-only payload APK if one is
     * ready, verified, and healthy; otherwise returns null to boot the bundled
     * Shell APK directly.
     */
    public static String initializeForProcess(ApplicationInfo aInfo) {
        if (aInfo == null || aInfo.dataDir == null || aInfo.dataDir.isEmpty()) {
            return null;
        }
        shellPackageName = aInfo.packageName != null ? aInfo.packageName : "";
        shellApkPath = aInfo.sourceDir != null ? aInfo.sourceDir : "";
        File filesDir = new File(aInfo.dataDir, "files");
        File root = new File(filesDir, RUNTIME_DIR_NAME);
        return initializeForRuntimeRoot(root);
    }

    /**
     * Pure-filesystem core of process bootstrap (directly unit-testable on JVM
     * without an Android runtime).
     */
    public static String initializeForRuntimeRoot(File root) {
        synchronized (LOCK) {
            runtimeRootDir = root;
            payloadActive = false;
            activePayloadPath = "";
            activePayloadVersion = "";
            activePayloadSha256 = "";
            activePayloadFeed = "";
            activeEntryApplication = "";
            activeEntryActivity = "";
            bootMarkedHealthy = false;
            cachedPayloadResources = null;
            cachedPayloadResourcesPath = "";

            if (root == null) {
                return null;
            }
            // If a staged payload was scheduled for next cold boot, promote it now
            // before opening any DEX classloader.
            promotePendingStagedPayloadIfMarked(root);

            File activeApk = new File(new File(root, ACTIVE_DIR), PAYLOAD_FILE_NAME);
            File activeMetaFile = new File(new File(root, ACTIVE_DIR), META_FILE_NAME);
            if (!activeApk.isFile() || activeApk.length() < 16 * 1024L || !activeMetaFile.isFile()) {
                return null;
            }

            Properties meta = readProperties(activeMetaFile);
            String expectedSha = meta.getProperty(KEY_SHA256, "").trim().toLowerCase(Locale.US);
            String version = meta.getProperty(KEY_VERSION, "").trim();
            if (expectedSha.isEmpty()) {
                clearDirectory(new File(root, ACTIVE_DIR));
                return null;
            }

            Set<String> quarantined = readQuarantinedHashes(root);
            if (quarantined.contains(expectedSha)) {
                lastRollbackReason = "Skipped quarantined payload v" + version;
                if (tryRollbackInternal(root, lastRollbackReason)) {
                    return initializeForRuntimeRoot(root);
                }
                clearDirectory(new File(root, ACTIVE_DIR));
                return null;
            }

            // Verify boot-health watchdog BEFORE loading DEX.
            File bootFile = new File(root, BOOT_STATE_FILE_NAME);
            Properties bootState = readProperties(bootFile);
            String trackedSha = bootState.getProperty(KEY_BOOT_SHA, "").trim().toLowerCase(Locale.US);
            boolean healthy = "true".equalsIgnoreCase(bootState.getProperty(KEY_BOOT_HEALTHY, "false"));
            int attempts = parseIntSafe(bootState.getProperty(KEY_BOOT_ATTEMPTS, "0"), 0);

            if (expectedSha.equals(trackedSha) && !healthy && attempts >= MAX_BOOT_ATTEMPTS) {
                String prevErr = bootState.getProperty(KEY_BOOT_LAST_ERROR, "").trim();
                String reason = "Auto-rolled back v" + version + " after " + attempts + " startup crash(es)"
                    + (prevErr.isEmpty() ? "" : ": " + prevErr);
                addQuarantinedHash(root, expectedSha);
                lastRollbackReason = reason;
                if (tryRollbackInternal(root, reason)) {
                    return initializeForRuntimeRoot(root);
                }
                clearDirectory(new File(root, ACTIVE_DIR));
                deleteQuietly(bootFile);
                return null;
            }

            // Integrity check against recorded SHA-256.
            String actualSha = computeSha256Hex(activeApk);
            if (!expectedSha.equals(actualSha)) {
                lastRollbackReason = "Payload v" + version + " failed integrity check; reverted to previous/shell";
                if (tryRollbackInternal(root, lastRollbackReason)) {
                    return initializeForRuntimeRoot(root);
                }
                clearDirectory(new File(root, ACTIVE_DIR));
                return null;
            }

            // Enforce Android 14+ (API 34+) strictly read-only DEX/APK requirement (mode 0444).
            if (!enforceReadOnly(activeApk)) {
                lastRollbackReason = "Could not lock payload v" + version + " read-only; reverted to shell";
                return null;
            }

            // Increment boot attempts until the app reports healthy after first frame.
            if (!expectedSha.equals(trackedSha)) {
                attempts = 0;
                healthy = false;
            }
            bootState.setProperty(KEY_BOOT_SHA, expectedSha);
            bootState.setProperty(KEY_BOOT_ATTEMPTS, Integer.toString(attempts + 1));
            bootState.setProperty(KEY_BOOT_HEALTHY, healthy ? "true" : "false");
            writeProperties(bootFile, bootState);

            payloadActive = true;
            activePayloadPath = activeApk.getAbsolutePath();
            activePayloadVersion = version;
            activePayloadSha256 = expectedSha;
            activePayloadFeed = meta.getProperty(KEY_FEED, "").trim();
            activeEntryApplication = meta.getProperty(KEY_ENTRY_APP, "").trim();
            activeEntryActivity = meta.getProperty(KEY_ENTRY_ACTIVITY, "").trim();

            installBootWatchdogHandler(root, expectedSha);
            return activePayloadPath;
        }
    }

    private static void installBootWatchdogHandler(final File root, final String activeSha) {
        try {
            final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
                if (!bootMarkedHealthy && payloadActive && activeSha.equals(activePayloadSha256)) {
                    try {
                        File bootFile = new File(root, BOOT_STATE_FILE_NAME);
                        Properties p = readProperties(bootFile);
                        int attempts = parseIntSafe(p.getProperty(KEY_BOOT_ATTEMPTS, "1"), 1);
                        p.setProperty(KEY_BOOT_SHA, activeSha);
                        p.setProperty(KEY_BOOT_ATTEMPTS, Integer.toString(Math.max(attempts, MAX_BOOT_ATTEMPTS)));
                        p.setProperty(KEY_BOOT_HEALTHY, "false");
                        String msg = throwable != null ? (throwable.getClass().getSimpleName() + ": " + throwable.getMessage()) : "Uncaught crash";
                        if (msg.length() > 180) msg = msg.substring(0, 180);
                        p.setProperty(KEY_BOOT_LAST_ERROR, msg);
                        writeProperties(bootFile, p);
                    } catch (Throwable ignored) {
                    }
                }
                if (previous != null) {
                    previous.uncaughtException(thread, throwable);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /**
     * Called once the app has completed startup (e.g., Application.onCreate or
     * first drawn Activity frame) to confirm the active payload boots cleanly.
     */
    public static void markBootHealthy() {
        synchronized (LOCK) {
            bootMarkedHealthy = true;
            if (!payloadActive || runtimeRootDir == null || activePayloadSha256.isEmpty()) {
                return;
            }
            File bootFile = new File(runtimeRootDir, BOOT_STATE_FILE_NAME);
            Properties p = readProperties(bootFile);
            p.setProperty(KEY_BOOT_SHA, activePayloadSha256);
            p.setProperty(KEY_BOOT_ATTEMPTS, "0");
            p.setProperty(KEY_BOOT_HEALTHY, "true");
            p.remove(KEY_BOOT_LAST_ERROR);
            writeProperties(bootFile, p);
        }
    }

    public static boolean isPayloadActive() {
        return payloadActive;
    }

    public static String getActivePayloadPath() {
        return activePayloadPath;
    }

    public static String getActivePayloadVersion() {
        return activePayloadVersion;
    }

    public static String getActivePayloadSha256() {
        return activePayloadSha256;
    }

    public static String getActiveEntryApplication() {
        return activeEntryApplication;
    }

    public static String getActiveEntryActivity() {
        return activeEntryActivity;
    }

    public static String getShellPackageName() {
        return shellPackageName;
    }

    /**
     * Returns the running app version: when a hot-swapped payload is active,
     * returns the payload's version; otherwise returns the bundled fallback version.
     */
    public static String getActiveAppVersion(String bundledVersionName) {
        if (payloadActive && activePayloadVersion != null && !activePayloadVersion.isEmpty()) {
            return activePayloadVersion;
        }
        return bundledVersionName != null ? bundledVersionName : "";
    }

    public static String consumeLastRollbackReason() {
        synchronized (LOCK) {
            String reason = lastRollbackReason;
            lastRollbackReason = "";
            return reason != null ? reason : "";
        }
    }

    public static RuntimeStatus getStatus(Context context) {
        File root = ensureRuntimeRoot(context);
        return getStatusForRoot(root);
    }

    public static RuntimeStatus getStatusForRoot(File root) {
        synchronized (LOCK) {
            boolean hasPrev = false;
            String prevVer = "";
            boolean hasStaged = false;
            String stagedVer = "";
            if (root != null) {
                File prevApk = new File(new File(root, PREVIOUS_DIR), PAYLOAD_FILE_NAME);
                File prevMeta = new File(new File(root, PREVIOUS_DIR), META_FILE_NAME);
                if (prevApk.isFile() && prevMeta.isFile()) {
                    hasPrev = true;
                    prevVer = readProperties(prevMeta).getProperty(KEY_VERSION, "");
                }
                File stagedApk = new File(new File(root, STAGING_DIR), PAYLOAD_FILE_NAME);
                File stagedMeta = new File(new File(root, STAGING_DIR), META_FILE_NAME);
                if (stagedApk.isFile() && stagedMeta.isFile()) {
                    hasStaged = true;
                    stagedVer = readProperties(stagedMeta).getProperty(KEY_VERSION, "");
                }
            }
            return new RuntimeStatus(
                CURRENT_SHELL_API_VERSION,
                payloadActive,
                activePayloadVersion,
                activePayloadSha256,
                activePayloadFeed,
                hasPrev,
                prevVer,
                hasStaged,
                stagedVer,
                lastRollbackReason
            );
        }
    }

    public static void captureShellResources(Context base) {
        if (base != null && shellBaseResources == null) {
            try {
                shellBaseResources = base.getResources();
                if (shellPackageName == null || shellPackageName.isEmpty()) {
                    shellPackageName = base.getPackageName();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Resolves a SystemUI-facing drawable resource ID against the installed Shell APK
     * (`base.apk`) so notifications never break if resource IDs shift in a hot-swapped payload.
     */
    public static int resolveShellDrawableId(Context context, String entryName, int fallbackResId) {
        if (!payloadActive || entryName == null || entryName.isEmpty()) {
            return fallbackResId;
        }
        Resources res = shellBaseResources;
        String pkg = shellPackageName;
        if (res == null && context != null) {
            res = context.getApplicationContext().getResources();
        }
        if ((pkg == null || pkg.isEmpty()) && context != null) {
            pkg = context.getPackageName();
        }
        if (res != null && pkg != null && !pkg.isEmpty()) {
            int id = res.getIdentifier(entryName, "drawable", pkg);
            if (id != 0) return id;
        }
        return fallbackResId;
    }

    /**
     * Resolves a SystemUI-facing mipmap resource ID against the installed Shell APK
     * (`base.apk`) for Recents/TaskDescription & launcher icons.
     */
    public static int resolveShellMipmapId(Context context, String entryName, int fallbackResId) {
        if (!payloadActive || entryName == null || entryName.isEmpty()) {
            return fallbackResId;
        }
        Resources res = shellBaseResources;
        String pkg = shellPackageName;
        if (res == null && context != null) {
            res = context.getApplicationContext().getResources();
        }
        if ((pkg == null || pkg.isEmpty()) && context != null) {
            pkg = context.getPackageName();
        }
        if (res != null && pkg != null && !pkg.isEmpty()) {
            int id = res.getIdentifier(entryName, "mipmap", pkg);
            if (id != 0) return id;
        }
        return fallbackResId;
    }

    /**
     * Creates or returns cached {@link Resources} backed by the active hot-swapped
     * payload APK using public {@link PackageManager#getResourcesForApplication}.
     * Returns null when running the bundled Shell directly.
     */
    public static Resources getOrCreatePayloadResources(Context base) {
        if (!payloadActive || activePayloadPath == null || activePayloadPath.isEmpty() || base == null) {
            return null;
        }
        synchronized (LOCK) {
            if (cachedPayloadResources != null && activePayloadPath.equals(cachedPayloadResourcesPath)) {
                return cachedPayloadResources;
            }
            try {
                PackageManager pm = base.getPackageManager();
                PackageInfo archiveInfo = pm.getPackageArchiveInfo(activePayloadPath, 0);
                if (archiveInfo == null || archiveInfo.applicationInfo == null) {
                    return null;
                }
                archiveInfo.applicationInfo.sourceDir = activePayloadPath;
                archiveInfo.applicationInfo.publicSourceDir = activePayloadPath;
                Resources res = pm.getResourcesForApplication(archiveInfo.applicationInfo);
                Resources baseRes = base.getResources();
                if (baseRes != null) {
                    syncResourcesConfig(res, baseRes.getConfiguration(), baseRes.getDisplayMetrics());
                }
                cachedPayloadResources = res;
                cachedPayloadResourcesPath = activePayloadPath;
                return res;
            } catch (Throwable t) {
                Log.w(TAG, "Failed to load payload resources; using shell resources", t);
                return null;
            }
        }
    }

    public static void syncPayloadConfiguration(Configuration config, DisplayMetrics metrics) {
        Resources res = cachedPayloadResources;
        if (res != null && config != null) {
            syncResourcesConfig(res, config, metrics);
        }
    }

    @SuppressWarnings("deprecation")
    private static void syncResourcesConfig(Resources res, Configuration config, DisplayMetrics metrics) {
        try {
            res.updateConfiguration(config, metrics);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Cryptographically verifies that a downloaded payload APK:
     *   1. Is a valid ZIP containing `classes.dex`
     *   2. Passes Android's APK signature verification (`GET_SIGNING_CERTIFICATES`)
     *   3. Is signed by the EXACT SAME X.509 certificate SHA-256 as the installed Shell APK
     */
    public static VerificationResult verifyPayloadSignatureMatchesShell(Context context, File apkFile) {
        if (context == null || apkFile == null || !apkFile.isFile() || apkFile.length() < 16 * 1024L) {
            return new VerificationResult(false, "", "", "", "", "Payload file is missing or too small");
        }
        if (!hasValidClassesDex(apkFile)) {
            return new VerificationResult(false, "", "", "", "", "Payload APK does not contain valid classes.dex");
        }
        String sha256 = computeSha256Hex(apkFile);
        if (sha256.isEmpty()) {
            return new VerificationResult(false, "", "", "", "", "Could not hash payload APK");
        }
        try {
            PackageManager pm = context.getPackageManager();
            Set<String> shellSigners = extractInstalledShellSignerHashes(pm, context.getPackageName());
            if (shellSigners.isEmpty()) {
                return new VerificationResult(false, sha256, "", "", "", "Could not read installed Shell signing certificate");
            }
            int flags = PackageManager.GET_ACTIVITIES | PackageManager.GET_META_DATA;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                flags |= PackageManager.GET_SIGNING_CERTIFICATES;
            } else {
                flags |= PackageManager.GET_SIGNATURES;
            }
            PackageInfo archiveInfo = pm.getPackageArchiveInfo(apkFile.getAbsolutePath(), flags);
            if (archiveInfo == null) {
                return new VerificationResult(false, sha256, "", "", "", "Android could not parse payload APK manifest");
            }
            Set<String> payloadSigners = extractPackageInfoSignerHashes(archiveInfo);
            if (payloadSigners.isEmpty()) {
                return new VerificationResult(false, sha256, "", "", "", "Payload APK has no valid signing certificate");
            }
            String matchedSigner = "";
            for (String s : payloadSigners) {
                if (shellSigners.contains(s)) {
                    matchedSigner = s;
                    break;
                }
            }
            if (matchedSigner.isEmpty()) {
                return new VerificationResult(
                    false,
                    sha256,
                    payloadSigners.iterator().next(),
                    "",
                    "",
                    "Payload APK signing key does not match this Onyx Shell build"
                );
            }
            String entryApp = archiveInfo.applicationInfo != null && archiveInfo.applicationInfo.className != null
                ? archiveInfo.applicationInfo.className
                : "";
            String entryAct = resolveEntryActivityName(archiveInfo);
            return new VerificationResult(true, sha256, matchedSigner, entryApp, entryAct, "Verified");
        } catch (Throwable t) {
            return new VerificationResult(false, sha256, "", "", "", "Signature verification failed: " + t.getMessage());
        }
    }

    private static String resolveEntryActivityName(PackageInfo info) {
        if (info == null) return "";
        if (info.applicationInfo != null && info.applicationInfo.metaData != null) {
            String explicit = info.applicationInfo.metaData.getString("onyx.payload.entry_activity");
            if (explicit != null && !explicit.trim().isEmpty()) {
                return explicit.trim();
            }
        }
        if (info.activities != null) {
            for (ActivityInfo act : info.activities) {
                if (act != null && act.name != null && act.name.endsWith("MainShellActivity")) {
                    return act.name;
                }
            }
            for (ActivityInfo act : info.activities) {
                if (act != null && act.name != null && act.exported) {
                    return act.name;
                }
            }
        }
        return "";
    }

    /**
     * Stages or immediately activates a verified payload APK inside `<filesDir>/onyx_runtime/`.
     * When `activateImmediately` is false, stores in `staging/` with `promote_on_boot=true` so
     * the next cold start (or idle pause transition) applies it automatically with zero interruption.
     */
    public static boolean stageOrActivatePayload(
        Context context,
        File sourceApk,
        String version,
        String sha256,
        String feedUrl,
        String entryApplication,
        String entryActivity,
        boolean activateImmediately
    ) {
        File root = ensureRuntimeRoot(context);
        return stageOrActivatePayloadInRoot(
            root,
            sourceApk,
            version,
            sha256,
            feedUrl,
            entryApplication,
            entryActivity,
            activateImmediately
        );
    }

    /** Pure-filesystem implementation (directly unit-testable on JVM). */
    public static boolean stageOrActivatePayloadInRoot(
        File root,
        File sourceApk,
        String version,
        String sha256,
        String feedUrl,
        String entryApplication,
        String entryActivity,
        boolean activateImmediately
    ) {
        if (root == null || sourceApk == null || !sourceApk.isFile() || sha256 == null || sha256.isEmpty()) {
            return false;
        }
        synchronized (LOCK) {
            try {
                if (!root.exists()) root.mkdirs();
                // Un-quarantine if user explicitly installs a freshly verified copy.
                removeQuarantinedHash(root, sha256.toLowerCase(Locale.US));

                File stagingDir = new File(root, STAGING_DIR);
                clearDirectory(stagingDir);
                stagingDir.mkdirs();

                File stagedApk = new File(stagingDir, PAYLOAD_FILE_NAME);
                copyFile(sourceApk, stagedApk);
                if (!enforceReadOnly(stagedApk)) {
                    clearDirectory(stagingDir);
                    return false;
                }

                Properties meta = new Properties();
                meta.setProperty(KEY_VERSION, version != null ? version.trim() : "");
                meta.setProperty(KEY_SHA256, sha256.trim().toLowerCase(Locale.US));
                meta.setProperty(KEY_FEED, feedUrl != null ? feedUrl.trim() : "");
                meta.setProperty(KEY_INSTALLED_AT, Long.toString(System.currentTimeMillis()));
                meta.setProperty(KEY_ENTRY_APP, entryApplication != null ? entryApplication.trim() : "");
                meta.setProperty(KEY_ENTRY_ACTIVITY, entryActivity != null ? entryActivity.trim() : "");
                meta.setProperty(KEY_PROMOTE_ON_BOOT, "true");
                writeProperties(new File(stagingDir, META_FILE_NAME), meta);

                if (activateImmediately) {
                    return promotePendingStagedPayloadIfMarked(root);
                }
                return true;
            } catch (Throwable t) {
                Log.e(TAG, "stageOrActivatePayload failed", t);
                return false;
            }
        }
    }

    /**
     * Promotes a staged payload to `active/` (saving any existing `active/` into `previous/`
     * for instant rollback) and clears the boot-attempt counter.
     */
    public static boolean promoteStagedPayloadNow(Context context) {
        File root = ensureRuntimeRoot(context);
        synchronized (LOCK) {
            return promotePendingStagedPayloadIfMarked(root);
        }
    }

    static boolean promotePendingStagedPayloadIfMarked(File root) {
        if (root == null) return false;
        File stagingDir = new File(root, STAGING_DIR);
        File stagedApk = new File(stagingDir, PAYLOAD_FILE_NAME);
        File stagedMetaFile = new File(stagingDir, META_FILE_NAME);
        if (!stagedApk.isFile() || !stagedMetaFile.isFile()) {
            return false;
        }
        Properties stagedMeta = readProperties(stagedMetaFile);
        if (!"true".equalsIgnoreCase(stagedMeta.getProperty(KEY_PROMOTE_ON_BOOT, "false"))) {
            return false;
        }
        File activeDir = new File(root, ACTIVE_DIR);
        File previousDir = new File(root, PREVIOUS_DIR);
        File activeApk = new File(activeDir, PAYLOAD_FILE_NAME);
        File activeMeta = new File(activeDir, META_FILE_NAME);

        // Preserve current active payload as `previous/` before overwriting.
        if (activeApk.isFile() && activeMeta.isFile()) {
            String curSha = readProperties(activeMeta).getProperty(KEY_SHA256, "");
            String newSha = stagedMeta.getProperty(KEY_SHA256, "");
            if (!curSha.equalsIgnoreCase(newSha)) {
                clearDirectory(previousDir);
                previousDir.mkdirs();
                try {
                    copyFile(activeApk, new File(previousDir, PAYLOAD_FILE_NAME));
                    enforceReadOnly(new File(previousDir, PAYLOAD_FILE_NAME));
                    copyFile(activeMeta, new File(previousDir, META_FILE_NAME));
                } catch (IOException ignored) {
                }
            }
        }

        clearDirectory(activeDir);
        activeDir.mkdirs();
        try {
            File targetApk = new File(activeDir, PAYLOAD_FILE_NAME);
            copyFile(stagedApk, targetApk);
            if (!enforceReadOnly(targetApk)) {
                return false;
            }
            stagedMeta.remove(KEY_PROMOTE_ON_BOOT);
            writeProperties(new File(activeDir, META_FILE_NAME), stagedMeta);
            clearDirectory(stagingDir);

            // Reset boot watchdog for the newly promoted payload.
            File bootFile = new File(root, BOOT_STATE_FILE_NAME);
            Properties boot = new Properties();
            boot.setProperty(KEY_BOOT_SHA, stagedMeta.getProperty(KEY_SHA256, "").toLowerCase(Locale.US));
            boot.setProperty(KEY_BOOT_ATTEMPTS, "0");
            boot.setProperty(KEY_BOOT_HEALTHY, "false");
            writeProperties(bootFile, boot);
            return true;
        } catch (IOException e) {
            Log.e(TAG, "Failed to promote staged payload", e);
            return false;
        }
    }

    /**
     * Rolls back from the active payload to `previous/payload.apk` (just like MiniMuse's
     * `previous.whl` rollback). Takes effect immediately on process restart.
     */
    public static boolean rollbackToPreviousPayload(Context context) {
        File root = ensureRuntimeRoot(context);
        synchronized (LOCK) {
            return tryRollbackInternal(root, "Rolled back by user");
        }
    }

    public static boolean rollbackToPreviousPayloadInRoot(File root) {
        synchronized (LOCK) {
            return tryRollbackInternal(root, "Rolled back by user");
        }
    }

    private static boolean tryRollbackInternal(File root, String reason) {
        if (root == null) return false;
        File prevDir = new File(root, PREVIOUS_DIR);
        File prevApk = new File(prevDir, PAYLOAD_FILE_NAME);
        File prevMeta = new File(prevDir, META_FILE_NAME);
        if (!prevApk.isFile() || !prevMeta.isFile()) {
            return false;
        }
        Properties meta = readProperties(prevMeta);
        String prevSha = meta.getProperty(KEY_SHA256, "").trim().toLowerCase(Locale.US);
        if (prevSha.isEmpty() || readQuarantinedHashes(root).contains(prevSha)) {
            return false;
        }
        File activeDir = new File(root, ACTIVE_DIR);
        clearDirectory(activeDir);
        activeDir.mkdirs();
        try {
            File targetApk = new File(activeDir, PAYLOAD_FILE_NAME);
            copyFile(prevApk, targetApk);
            if (!enforceReadOnly(targetApk)) {
                return false;
            }
            copyFile(prevMeta, new File(activeDir, META_FILE_NAME));
            clearDirectory(prevDir);

            File bootFile = new File(root, BOOT_STATE_FILE_NAME);
            Properties boot = new Properties();
            boot.setProperty(KEY_BOOT_SHA, prevSha);
            boot.setProperty(KEY_BOOT_ATTEMPTS, "0");
            boot.setProperty(KEY_BOOT_HEALTHY, "false");
            writeProperties(bootFile, boot);
            lastRollbackReason = reason != null ? reason : "";
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Clears all hot-swapped payloads so the next process start boots directly
     * into the built-in Shell APK.
     */
    public static void resetToBundledShell(Context context) {
        File root = ensureRuntimeRoot(context);
        resetToBundledShellInRoot(root);
    }

    public static void resetToBundledShellInRoot(File root) {
        synchronized (LOCK) {
            if (root == null) return;
            clearDirectory(new File(root, ACTIVE_DIR));
            clearDirectory(new File(root, STAGING_DIR));
            clearDirectory(new File(root, PREVIOUS_DIR));
            deleteQuietly(new File(root, BOOT_STATE_FILE_NAME));
            deleteQuietly(new File(root, QUARANTINE_FILE_NAME));
        }
    }

    /**
     * Cleanly restarts the Onyx process in-place (just like MiniMuse's in-place
     * runtime restart) so the Shell's `instantiateClassLoader` boots straight into
     * the newly activated hot-swap payload with ZERO Samsung PackageInstaller UI.
     */
    public static void restartProcessInPlace(Context context) {
        if (context == null) return;
        try {
            Context appCtx = context.getApplicationContext();
            PackageManager pm = appCtx.getPackageManager();
            Intent launch = pm.getLaunchIntentForPackage(appCtx.getPackageName());
            if (launch != null && launch.getComponent() != null) {
                Intent restart = Intent.makeRestartActivityTask(launch.getComponent());
                restart.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                appCtx.startActivity(restart);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Relaunch intent failed during hot-swap restart", t);
        } finally {
            Runtime.getRuntime().exit(0);
        }
    }

    // -------------------------------------------------------------------------
    // Helpers (pure Java + public Android SDK)
    // -------------------------------------------------------------------------

    private static File ensureRuntimeRoot(Context context) {
        if (runtimeRootDir != null) return runtimeRootDir;
        if (context == null) return null;
        File root = new File(context.getApplicationContext().getFilesDir(), RUNTIME_DIR_NAME);
        runtimeRootDir = root;
        return root;
    }

    public static boolean hasValidClassesDex(File apkFile) {
        try (ZipFile zip = new ZipFile(apkFile)) {
            ZipEntry dex = zip.getEntry("classes.dex");
            return dex != null && dex.getSize() > 1024L;
        } catch (Throwable t) {
            return false;
        }
    }

    public static String computeSha256Hex(File file) {
        if (file == null || !file.isFile()) return "";
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            try (FileInputStream fis = new FileInputStream(file)) {
                int n;
                while ((n = fis.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
            }
            return toHex(md.digest());
        } catch (Throwable t) {
            return "";
        }
    }

    private static Set<String> extractInstalledShellSignerHashes(PackageManager pm, String pkg) throws Exception {
        int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
            ? PackageManager.GET_SIGNING_CERTIFICATES
            : PackageManager.GET_SIGNATURES;
        PackageInfo info = pm.getPackageInfo(pkg, flags);
        return extractPackageInfoSignerHashes(info);
    }

    @SuppressWarnings("deprecation")
    private static Set<String> extractPackageInfoSignerHashes(PackageInfo info) throws Exception {
        Set<String> hashes = new HashSet<>();
        if (info == null) return hashes;
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && info.signingInfo != null) {
            SigningInfo si = info.signingInfo;
            Signature[] sigs = si.hasMultipleSigners()
                ? si.getApkContentsSigners()
                : si.getSigningCertificateHistory();
            if (sigs != null) {
                for (Signature s : sigs) {
                    if (s != null) {
                        hashes.add(toHex(md.digest(s.toByteArray())));
                    }
                }
            }
        }
        if (hashes.isEmpty() && info.signatures != null) {
            for (Signature s : info.signatures) {
                if (s != null) {
                    hashes.add(toHex(md.digest(s.toByteArray())));
                }
            }
        }
        return hashes;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
    }

    public static boolean enforceReadOnly(File file) {
        if (file == null || !file.isFile()) return false;
        try {
            // Public POSIX chmod 0400 (API 21+) enforces owner-read-only with zero write/group/world
            // bits for strictest Android 14–17 Safer Dynamic Code Loading compliance.
            Os.chmod(file.getAbsolutePath(), 0400);
        } catch (Throwable ignored) {
        }
        boolean ro = file.setWritable(false, false);
        file.setReadable(true, true);
        return ro || !file.canWrite();
    }

    private static void copyFile(File src, File dst) throws IOException {
        if (dst.exists()) {
            makeWritableQuietly(dst);
            dst.delete();
        }
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        byte[] buf = new byte[64 * 1024];
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            out.getFD().sync();
        }
    }

    private static void makeWritableQuietly(File file) {
        try {
            Os.chmod(file.getAbsolutePath(), 0600);
        } catch (Throwable ignored) {
        }
        try {
            file.setWritable(true, true);
        } catch (Throwable ignored) {
        }
    }

    private static void deleteQuietly(File file) {
        if (file == null || !file.exists()) return;
        makeWritableQuietly(file);
        file.delete();
    }

    private static void clearDirectory(File dir) {
        if (dir == null || !dir.exists()) return;
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory()) {
                    clearDirectory(child);
                }
                deleteQuietly(child);
            }
        }
    }

    private static Properties readProperties(File file) {
        Properties props = new Properties();
        if (file == null || !file.isFile()) return props;
        try (FileInputStream fis = new FileInputStream(file)) {
            props.load(fis);
        } catch (Throwable ignored) {
        }
        return props;
    }

    private static void writeProperties(File file, Properties props) {
        if (file == null || props == null) return;
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        makeWritableQuietly(file);
        try (FileOutputStream fos = new FileOutputStream(file)) {
            props.store(fos, "Onyx Shell Runtime");
            fos.flush();
        } catch (Throwable ignored) {
        }
    }

    private static Set<String> readQuarantinedHashes(File root) {
        Set<String> set = new HashSet<>();
        File f = new File(root, QUARANTINE_FILE_NAME);
        if (!f.isFile()) return set;
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = br.readLine()) != null) {
                String clean = line.trim().toLowerCase(Locale.US);
                if (!clean.isEmpty()) set.add(clean);
            }
        } catch (Throwable ignored) {
        }
        return set;
    }

    private static void addQuarantinedHash(File root, String sha256) {
        if (root == null || sha256 == null || sha256.isEmpty()) return;
        Set<String> set = readQuarantinedHashes(root);
        set.add(sha256.trim().toLowerCase(Locale.US));
        writeQuarantinedHashes(root, set);
    }

    private static void removeQuarantinedHash(File root, String sha256) {
        if (root == null || sha256 == null || sha256.isEmpty()) return;
        Set<String> set = readQuarantinedHashes(root);
        if (set.remove(sha256.trim().toLowerCase(Locale.US))) {
            writeQuarantinedHashes(root, set);
        }
    }

    private static void writeQuarantinedHashes(File root, Set<String> hashes) {
        File f = new File(root, QUARANTINE_FILE_NAME);
        if (hashes.isEmpty()) {
            deleteQuietly(f);
            return;
        }
        try (FileWriter fw = new FileWriter(f, false)) {
            for (String h : hashes) {
                fw.write(h);
                fw.write('\n');
            }
        } catch (Throwable ignored) {
        }
    }

    private static int parseIntSafe(String raw, int fallback) {
        if (raw == null) return fallback;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
