package dev.trueform.player.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.media3.common.util.UnstableApi
import dev.trueform.player.MainActivity
import dev.trueform.player.TrueformApp
import dev.trueform.player.settings.S
import dev.trueform.player.settings.Settings
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * When sync runs (docs/plan/12-sync.md 6.4): a periodic job on the chosen network, and "Sync now", a user-initiated
 * data-transfer job on Android 14+ (no time limit) and a normal job before that (stopped after about 10 minutes; the next
 * run continues, downloads resume).
 */
object SyncJob {
    private const val PERIODIC = 4101
    private const val NOW = 4102
    private const val SOON = 4104
    private const val CHANNEL = "sync"
    private const val NOTIFICATION = 4103

    private fun component(context: Context) = ComponentName(context, SyncJobService::class.java)

    private fun network(settings: Settings) =
        if (settings[S.syncMobileData]) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_UNMETERED

    /** (Re)schedules the periodic job from the settings; none while unpaired or "Sync automatically" is off. */
    fun schedule(context: Context, settings: Settings, paired: Boolean) {
        val js = context.getSystemService(JobScheduler::class.java)
        if (!paired || !settings[S.syncAuto]) {
            js.cancel(PERIODIC)
            return
        }
        val every = settings[S.syncEvery].minutes * 60_000L
        val existing = js.getPendingJob(PERIODIC)
        if (existing != null && existing.intervalMillis == every && existing.networkType == network(settings) &&
            existing.isRequireCharging == settings[S.syncCharging]) return
        js.schedule(JobInfo.Builder(PERIODIC, component(context))
            .setPeriodic(every)
            .setRequiredNetworkType(network(settings))
            .setRequiresCharging(settings[S.syncCharging])
            .setPersisted(true)
            .build())
    }

    /** "Sync now": soon, on the chosen network; on Android 14+ as a user-initiated transfer (call while the app is visible). */
    fun syncNow(context: Context, settings: Settings) {
        val b = JobInfo.Builder(NOW, component(context)).setRequiredNetworkType(network(settings))
        if (Build.VERSION.SDK_INT >= 34) b.setUserInitiated(true)
        runCatching { context.getSystemService(JobScheduler::class.java).schedule(b.build()) }.onFailure {
            // not allowed as user-initiated right now (the app went to the background): a normal job then
            context.getSystemService(JobScheduler::class.java).schedule(
                JobInfo.Builder(NOW, component(context)).setRequiredNetworkType(network(settings)).build())
        }
    }

    /** At app start: a run soon, as a normal job (no notification), on the chosen network. */
    fun soon(context: Context, settings: Settings) {
        runCatching {
            context.getSystemService(JobScheduler::class.java).schedule(
                JobInfo.Builder(SOON, component(context)).setRequiredNetworkType(network(settings)).build())
        }
    }

    fun cancelAll(context: Context) = context.getSystemService(JobScheduler::class.java).let { it.cancel(PERIODIC); it.cancel(NOW); it.cancel(SOON) }

    internal fun notification(context: Context, server: String): Notification {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Music sync", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Syncing music")
            .setContentText("With ${server.ifBlank { "your PC" }}")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    internal const val NOW_ID = NOW
    internal const val NOTIFICATION_ID = NOTIFICATION
}

@UnstableApi
class SyncJobService : JobService() {
    /** By job id: the periodic run and "Sync now" may be here together, and each is stopped on its own. */
    private val jobs = java.util.concurrent.ConcurrentHashMap<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val g = (application as TrueformApp).graph
        if (Build.VERSION.SDK_INT >= 34 && params.jobId == SyncJob.NOW_ID && params.isUserInitiatedJob) {
            setNotification(params, SyncJob.NOTIFICATION_ID, SyncJob.notification(this, g.sync.conf.serverName),
                JOB_END_NOTIFICATION_POLICY_REMOVE)
        }
        jobs[params.jobId] = g.io.launch {
            val me = coroutineContext[Job]
            try {
                g.sync.runSync(stopped = { me?.isCancelled == true })
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    /** Told to stop (network gone, time up): "Sync now" tries again; the periodic job comes back by itself. */
    override fun onStopJob(params: JobParameters): Boolean {
        jobs.remove(params.jobId)?.cancel()
        return params.jobId == SyncJob.NOW_ID
    }
}
