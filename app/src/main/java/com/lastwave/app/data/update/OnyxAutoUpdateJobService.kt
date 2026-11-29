package com.lastwave.app.data.update

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Android built-in [JobScheduler] background auto-update service.
 *
 * Runs periodically every 15 minutes whenever the device has network connectivity —
 * even while Onyx Music is completely closed — checking GitHub releases, downloading
 * & cryptographically verifying the new APK into `filesDir/updates/`, and silently
 * applying it via Android's native `PackageInstaller` (`USER_ACTION_NOT_REQUIRED`)
 * when idle (or posting a 1-tap ready notification if OS confirmation is still needed).
 */
class OnyxAutoUpdateJobService : JobService() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface UpdateJobEntryPoint {
        fun appUpdateManager(): AppUpdateManager
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val appCtx = applicationContext
        val prefs = appCtx.getSharedPreferences(AppUpdateManager.PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(AppUpdateManager.KEY_AUTO_INSTALL, true)) {
            cancel(appCtx)
            jobFinished(params, false)
            return false
        }

        activeJob?.cancel()
        activeJob = serviceScope.launch {
            var needsRetry = false
            try {
                val entry = EntryPointAccessors.fromApplication(appCtx, UpdateJobEntryPoint::class.java)
                val succeeded = entry.appUpdateManager().runBackgroundAutoUpdatePass()
                needsRetry = !succeeded
            } catch (t: Throwable) {
                Log.w(TAG, "Background auto-update job failed: ${t.message}")
                needsRetry = true
            } finally {
                jobFinished(params, needsRetry)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        activeJob?.cancel()
        return true
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }

    companion object {
        private const val TAG = "OnyxAutoUpdateJob"
        const val PERIODIC_JOB_ID = 4192
        const val IMMEDIATE_JOB_ID = 4193
        private const val PERIODIC_INTERVAL_MS = 15L * 60L * 1000L
        private const val BACKOFF_INITIAL_MS = 5L * 60L * 1000L

        /** Ensures periodic schedule matches the user's current Auto-Update preference (ON by default). */
        fun syncSchedule(context: Context) {
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences(AppUpdateManager.PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getBoolean(AppUpdateManager.KEY_AUTO_INSTALL, true)) {
                schedule(appCtx)
            } else {
                cancel(appCtx)
            }
        }

        /** Schedules the 15-minute periodic background auto-update check (idempotent). */
        fun schedule(context: Context) {
            runCatching {
                val appCtx = context.applicationContext
                val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
                if (scheduler.getPendingJob(PERIODIC_JOB_ID) != null) return
                val component = ComponentName(appCtx, OnyxAutoUpdateJobService::class.java)
                val info = JobInfo.Builder(PERIODIC_JOB_ID, component)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(PERIODIC_INTERVAL_MS)
                    .setBackoffCriteria(BACKOFF_INITIAL_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                    .build()
                scheduler.schedule(info)
            }
        }

        /** Cancels all scheduled background auto-update jobs immediately. */
        fun cancel(context: Context) {
            runCatching {
                val scheduler = context.applicationContext
                    .getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
                scheduler.cancel(PERIODIC_JOB_ID)
                scheduler.cancel(IMMEDIATE_JOB_ID)
            }
        }
    }
}
