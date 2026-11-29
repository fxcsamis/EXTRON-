package com.jarvis.assistant.data.model

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class ChatTurn(
    val id: String = UUID.randomUUID().toString(),
    val userTranscript: String,
    val jarvisResponse: String,
    val timestamp: Long = System.currentTimeMillis(),
    val status: String? = STATUS_SUCCESS
) {
    val resolvedStatus: String
        get() = when (status) {
            STATUS_PROCESSING, STATUS_SUCCESS, STATUS_FAILED -> status
            else -> STATUS_SUCCESS
        }

    val formattedTime: String
        get() {
            val sdf = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            return sdf.format(Date(timestamp))
        }

    companion object {
        const val STATUS_PROCESSING = "processing"
        const val STATUS_SUCCESS = "success"
        const val STATUS_FAILED = "failed"
    }
}
