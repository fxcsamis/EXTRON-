package com.jarvis.assistant.automation.agent

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * WorkManager worker that drives ARKITAK's closed-loop Autonomous Intelligence
 * on a 15-minute cadence even when the UI or Gemini Live WebSocket is closed.
 */
class AutonomousIntelligenceWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            AutonomousIntelligenceEngine.runAutonomousCycle(applicationContext)
            Result.success()
        } catch (t: Throwable) {
            Log.w(TAG, "Autonomous cycle failed: ${t.message}")
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val TAG = "AutonomousIntelWorker"
        const val UNIQUE_WORK_NAME = "arkitak_autonomous_intel_periodic"

        fun schedulePeriodic(context: Context) {
            runCatching {
                val request = PeriodicWorkRequestBuilder<AutonomousIntelligenceWorker>(15, TimeUnit.MINUTES)
                    .addTag(UNIQUE_WORK_NAME)
                    .build()
                WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                    UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
            }
        }
    }
}
