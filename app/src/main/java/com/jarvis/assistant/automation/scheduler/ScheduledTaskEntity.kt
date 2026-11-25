package com.jarvis.assistant.automation.scheduler

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "scheduled_tasks")
data class ScheduledTaskEntity(
    @PrimaryKey
    val id: String,
    val title: String,
    val promptOrCommand: String,
    val scheduleSpec: String,
    val kind: String,
    val status: String,
    val nextRunAtMs: Long,
    val lastRunAtMs: Long = 0L,
    val runCount: Int = 0,
    val lastStatus: String = "pending",
    val workName: String,
    val deliverViaTelegram: Boolean = true,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    companion object {
        const val STATUS_ACTIVE = "ACTIVE"
        const val STATUS_PAUSED = "PAUSED"
        const val STATUS_COMPLETED = "COMPLETED"
        const val STATUS_CANCELLED = "CANCELLED"
    }
}
