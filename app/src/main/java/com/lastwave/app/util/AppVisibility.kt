package com.lastwave.app.util

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide "is any LastWave screen on display" flag.
 *
 * Lets background work (the playback progress ticker in particular) relax its
 * cadence while nothing is drawn: a 60ms clock only matters for an on-screen
 * seek bar or lyrics, and running it with the screen off costs battery for
 * no visible benefit. Started-activity counting survives configuration
 * changes (the new instance starts before the old one stops).
 */
object AppVisibility {
    private val startedActivities = AtomicInteger(0)
    private val resumedActivities = AtomicInteger(0)
    private val installed = AtomicBoolean(false)
    private val resumedActivityRef = AtomicReference<WeakReference<Activity>?>(null)
    private val _visibilityFlow = MutableStateFlow(false)
    private val _foregroundFlow = MutableStateFlow(false)

    /** Reactive foreground visibility flow for instant resume-triggered live sync. */
    val visibilityFlow: StateFlow<Boolean> = _visibilityFlow.asStateFlow()

    /**
     * Emits true only while an activity is actually resumed (interactive), not merely
     * started behind a lock screen or while the display is off. Network sync jobs use
     * this so a system broadcast or lock-screen launch cannot start a background storm.
     */
    val foregroundFlow: StateFlow<Boolean> = _foregroundFlow.asStateFlow()

    /** True while at least one activity is started (visible to the user). */
    val isVisible: Boolean
        get() = startedActivities.get() > 0

    /** True while at least one activity is resumed and interactive. */
    val isForeground: Boolean
        get() = resumedActivities.get() > 0

    /** Currently resumed foreground activity, if any (safe for foreground-only launches). */
    val resumedActivity: Activity?
        get() = resumedActivityRef.get()?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

    /**
     * JVM unit tests have no Android lifecycle callbacks; simulate a resumed
     * foreground activity (or clear it) so foreground-gated loads can run.
     */
    @androidx.annotation.VisibleForTesting
    fun setForegroundForTest(foreground: Boolean) {
        startedActivities.set(if (foreground) 1 else 0)
        resumedActivities.set(if (foreground) 1 else 0)
        _foregroundFlow.value = foreground
        _visibilityFlow.value = foreground
        if (!foreground) resumedActivityRef.set(null)
    }

    fun install(application: Application) {
        if (!installed.compareAndSet(false, true)) return
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                startedActivities.incrementAndGet()
                _visibilityFlow.value = true
                com.lastwave.app.diagnostics.SessionMarker.noteActivity(application, uiVisible = true)
            }

            override fun onActivityStopped(activity: Activity) {
                // Never go negative if a callback is ever missed.
                val left = startedActivities.updateAndGet { (it - 1).coerceAtLeast(0) }
                if (left == 0) {
                    _visibilityFlow.value = false
                    com.lastwave.app.diagnostics.SessionMarker.noteActivity(application, uiVisible = false)
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) {
                resumedActivityRef.set(WeakReference(activity))
                resumedActivities.incrementAndGet()
                _foregroundFlow.value = true
            }
            override fun onActivityPaused(activity: Activity) {
                val current = resumedActivityRef.get()?.get()
                if (current === activity) {
                    resumedActivityRef.set(null)
                }
                val left = resumedActivities.updateAndGet { (it - 1).coerceAtLeast(0) }
                if (left == 0) _foregroundFlow.value = false
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                val current = resumedActivityRef.get()?.get()
                if (current === activity) {
                    resumedActivityRef.set(null)
                }
            }
        })
    }
}
