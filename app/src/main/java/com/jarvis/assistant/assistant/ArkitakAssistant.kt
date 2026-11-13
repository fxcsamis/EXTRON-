package com.jarvis.assistant.assistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.jarvis.assistant.background.JarvisConversationService

/**
 * Lets ARKITAK be chosen as the phone's default digital assistant
 * (Settings > Default apps > Digital assistant app). The power-button / corner-swipe gesture then
 * wakes ARKITAK. Being the default assistant also helps Android allow background microphone starts.
 */
class ArkitakVoiceInteractionService : VoiceInteractionService()

class ArkitakVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = ArkitakSession(this)
}

class ArkitakSession(context: Context) : VoiceInteractionSession(context) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, JarvisConversationService::class.java)
                    .setAction(JarvisConversationService.ACTION_START_CONVERSATION)
            )
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ArkitakAssistant", e) }
        hide()
    }
}

/** Android requires an assistant to declare a recognition service; ARKITAK listens through its own engine. */
class ArkitakRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        try {
            listener?.error(SpeechRecognizer.ERROR_CLIENT)
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ArkitakAssistant", e) }
    }

    override fun onCancel(listener: Callback?) {}

    override fun onStopListening(listener: Callback?) {}
}
