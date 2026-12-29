package expo.modules.nativeutil

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/** App-owned, text-only polling. The platform decides when the periodic job actually runs. */
class NativeRemotePollJob : JobService() {
    companion object {
        private const val JOB_ID = 0x59435250
        private const val INTERVAL_MS = 15 * 60 * 1000L
        private val worker = Executors.newSingleThreadExecutor()

        fun reconcile(context: Context, enabled: Boolean, persisted: Boolean): Boolean {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
            return runCatching {
                if (!enabled) {
                    scheduler.cancel(JOB_ID)
                    return@runCatching true
                }
                val previous = scheduler.getPendingJob(JOB_ID)
                if (previous?.isPersisted == persisted) return@runCatching true
                if (previous != null) scheduler.cancel(JOB_ID)
                val poll = JobInfo.Builder(JOB_ID, ComponentName(context, NativeRemotePollJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(INTERVAL_MS)
                    // Persistence requires separate, explicit reboot opt-in.
                    // The default service is not direct-boot-aware; it uses unlocked app storage.
                    .setPersisted(persisted)
                    .build()
                scheduler.schedule(poll) == JobScheduler.RESULT_SUCCESS
            }.getOrDefault(false)
        }
    }

    private class Run(val params: JobParameters) {
        val cancelled = AtomicBoolean(false)
        var future: Future<*>? = null
    }

    // JobService callbacks and completion both use the main thread.
    private var active: Run? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onStartJob(params: JobParameters): Boolean {
        active?.let { it.cancelled.set(true); it.future?.cancel(true) }
        val run = Run(params)
        active = run
        run.future = worker.submit {
            try {
                NativeRemoteReceiver.pollScheduled(applicationContext) { run.cancelled.get() }
            } finally {
                main.post {
                    if (active === run && !run.cancelled.get()) {
                        active = null
                        jobFinished(run.params, false)
                    }
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        active?.takeIf { it.params === params || it.params.jobId == params.jobId }?.let {
            active = null
            it.cancelled.set(true)
            it.future?.cancel(true)
        }
        // A transient failure is retried at the next regular slot, not an urgent reschedule.
        return false
    }

    override fun onDestroy() {
        active?.let {
            it.cancelled.set(true)
            it.future?.cancel(true)
        }
        active = null
        super.onDestroy()
    }
}
