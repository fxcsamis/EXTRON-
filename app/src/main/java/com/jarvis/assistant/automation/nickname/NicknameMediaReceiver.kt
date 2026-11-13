package com.jarvis.assistant.automation.nickname

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Pause/Resume/Stop taps from the "now playing" media notification (lock screen / status bar). */
class NicknameMediaReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            NicknamePlayer.ACTION_PAUSE -> NicknamePlayer.pause()
            NicknamePlayer.ACTION_RESUME -> NicknamePlayer.resume()
            NicknamePlayer.ACTION_STOP -> NicknamePlayer.stop(context)
        }
    }
}
