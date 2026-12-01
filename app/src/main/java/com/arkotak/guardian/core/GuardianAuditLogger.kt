package com.arkotak.guardian.core

import android.content.Context
import com.arkotak.guardian.data.BlockingAuditEntity
import com.arkotak.guardian.data.GuardianDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

object GuardianAuditLogger {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun logAsync(
        context: Context,
        domainType: String,
        target: String,
        action: String,
        source: String,
        details: String = "",
        nowMs: Long = System.currentTimeMillis()
    ) {
        val app = context.applicationContext
        scope.launch {
            runCatching {
                GuardianDatabase.getInstance(app).auditDao().insert(
                    BlockingAuditEntity(
                        dateKey = TimeTools.getCurrentDate(nowMs),
                        timestampMs = nowMs,
                        domainType = domainType,
                        target = target,
                        action = action,
                        source = source,
                        details = details
                    )
                )
            }
        }
    }

    suspend fun logBlocking(
        context: Context,
        domainType: String,
        target: String,
        action: String,
        source: String,
        details: String = "",
        nowMs: Long = System.currentTimeMillis()
    ) {
        runCatching {
            GuardianDatabase.getInstance(context.applicationContext).auditDao().insert(
                BlockingAuditEntity(
                    dateKey = TimeTools.getCurrentDate(nowMs),
                    timestampMs = nowMs,
                    domainType = domainType,
                    target = target,
                    action = action,
                    source = source,
                    details = details
                )
            )
        }
    }
}
