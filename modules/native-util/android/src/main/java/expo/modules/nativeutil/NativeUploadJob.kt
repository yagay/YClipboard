package expo.modules.nativeutil

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/** Best-effort upload of only the existing app-owned queue item. No foreground service. */
class NativeUploadJob : JobService() {
    companion object {
        private const val JOB_ID = 0x59435550
        private const val GENERATION_EXTRA = "generation"
        private const val DELAY_MS = 45_000L
        private val worker = Executors.newSingleThreadExecutor()

        // Null only before the first start after process creation. An empty generation revokes
        // a queued or running attempt even if its OS cancellation callback is still in flight.
        @Volatile private var generation: String? = null

        @Synchronized
        fun schedule(context: Context, initial: Boolean): Boolean {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
            val next = UUID.randomUUID().toString()
            val scheduled = runCatching {
                val job = JobInfo.Builder(JOB_ID, ComponentName(context, NativeUploadJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(if (initial) 0L else DELAY_MS)
                    .setBackoffCriteria(DELAY_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                    .setExtras(PersistableBundle().apply { putString(GENERATION_EXTRA, next) })
                    // The platform may delay execution; nothing is persisted across a reboot.
                    .build()
                scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
            }.getOrDefault(false)
            if (scheduled) generation = next
            return scheduled
        }

        @Synchronized
        fun cancel(context: Context) {
            generation = ""
            runCatching { context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID) }
        }

        @Synchronized
        private fun claim(ticket: String): Boolean {
            if (generation == null) generation = ticket
            return generation == ticket
        }
    }

    private class Run(val params: JobParameters, val generation: String) {
        val stopped = AtomicBoolean(false)
        var future: Future<*>? = null
    }

    // These callbacks and completion run on the main thread; the worker only reads the token.
    private val main = Handler(Looper.getMainLooper())
    private var active: Run? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (params.jobId != JOB_ID) return false
        val ticket = params.extras.getString(GENERATION_EXTRA)?.takeIf { it.isNotEmpty() }
            ?: return false
        if (!claim(ticket)) return false

        active?.let(::stop)
        val run = Run(params, ticket)
        active = run
        run.future = worker.submit {
            val isCancelled = { run.stopped.get() || generation != ticket }
            val needsRetry = runCatching {
                if (isCancelled()) false
                else NativeRemoteReceiver.runQueuedUpload(applicationContext, isCancelled)
            }.getOrDefault(false)
            main.post {
                if (active === run) {
                    active = null
                    jobFinished(run.params, needsRetry && !isCancelled())
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val run = active ?: return false
        if (params.jobId != JOB_ID || run.generation != params.extras.getString(GENERATION_EXTRA)) {
            return false
        }
        active = null
        stop(run)
        // A lost network or other Android constraint can retry. An app cancel/replacement cannot.
        return generation == run.generation
    }

    override fun onDestroy() {
        active?.let(::stop)
        active = null
        super.onDestroy()
    }

    private fun stop(run: Run) {
        run.stopped.set(true)
        run.future?.cancel(true)
    }
}
