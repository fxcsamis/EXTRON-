package com.jarvis.assistant.automation.agent

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Ensures strict sequential execution of all UI mutation actions.
 * Guarantees that clicks, text inputs, scrolls, and key presses NEVER run concurrently,
 * preventing race conditions, overlapping gestures, and corrupted UI states.
 */
object SerializedActionExecutor {
    private const val TAG = "SerializedActionExec"
    private val mutex = Mutex()
    private val isCancelled = AtomicBoolean(false)
    private val taskGeneration = AtomicLong(0L)

    val isBusy: Boolean
        get() = mutex.isLocked

    private fun safeLogD(msg: String) {
        try { Log.d(TAG, msg) } catch (_: Throwable) {}
    }

    private fun safeLogI(msg: String) {
        try { Log.i(TAG, msg) } catch (_: Throwable) {}
    }

    private fun safeLogW(msg: String) {
        try { Log.w(TAG, msg) } catch (_: Throwable) {}
    }

    private fun safeLogE(msg: String, tr: Throwable? = null) {
        try {
            if (tr != null) Log.e(TAG, msg, tr) else Log.e(TAG, msg)
        } catch (_: Throwable) {}
    }

    fun cancelAllPendingActions() {
        safeLogW("Cancelling all active/pending UI actions")
        isCancelled.set(true)
        taskGeneration.incrementAndGet()
    }


    /** Starts a fresh task epoch; actions queued by an older task remain invalid. */
    fun startNewTask(): Long {
        isCancelled.set(false)
        return taskGeneration.incrementAndGet()
    }

    /**
     * Executes the given UI mutation block exclusively under a Mutex.
     * Only one block can execute at a time across the entire application.
     */
    suspend fun <T> execute(
        actionName: String,
        timeoutMs: Long = 15_000L,
        expectedGeneration: Long? = null,
        block: suspend () -> T
    ): T? {
        // Capture before waiting for the mutex so cancellation followed by a new task
        // cannot accidentally revive an older queued mutation.
        val submittedGeneration = expectedGeneration ?: taskGeneration.get()
        return withContext(Dispatchers.IO) {
        if (isCancelled.get() || submittedGeneration != taskGeneration.get()) {
            safeLogW("Action '$actionName' rejected: Task is cancelled")
            return@withContext null
        }

        val startTime = System.currentTimeMillis()
        safeLogD("Requesting lock for UI action: '$actionName'")

        mutex.withLock {
            if (isCancelled.get() || submittedGeneration != taskGeneration.get()) {
                safeLogW("Action '$actionName' aborted after lock acquisition: Task is cancelled")
                return@withLock null
            }

            safeLogI(">>> STARTING SERIALIZED ACTION: '$actionName'")
            try {
                val result = withTimeoutOrNull(timeoutMs) {
                    block()
                }

                val elapsed = System.currentTimeMillis() - startTime
                if (result == null) {
                    safeLogE("!!! ACTION TIMED OUT after ${elapsed}ms: '$actionName'")
                } else {
                    safeLogI("<<< COMPLETED ACTION '$actionName' in ${elapsed}ms")
                }
                return@withLock result
            } catch (e: CancellationException) {
                safeLogW("Action '$actionName' was cancelled: ${e.message}")
                throw e
            } catch (e: Exception) {
                safeLogE("Exception during action '$actionName': ${e.message}", e)
                return@withLock null
            }
        }
        }
    }
}
