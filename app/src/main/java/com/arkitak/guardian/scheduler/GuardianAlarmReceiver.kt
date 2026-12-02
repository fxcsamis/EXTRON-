package com.arkitak.guardian.scheduler

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.core.ScheduleUtils
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.focus.FocusEngine
import com.arkitak.guardian.strike.StrikeModeEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class GuardianAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext
        val action = intent?.action ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (action) {
                    GuardianConstants.ACTION_STRIKE_CHECK -> {
                        StrikeModeEngine.evaluateStrike(app)
                    }
                    GuardianConstants.ACTION_FOCUS_END -> {
                        FocusEngine.endFocus(
                            context = app,
                            confirmed = true,
                            completedNormally = true,
                            reason = "Scheduled Focus timer completed"
                        )
                    }
                    GuardianConstants.ACTION_FOCUS_START -> {
                        val ruleId = intent.getStringExtra(GuardianConstants.EXTRA_RULE_ID).orEmpty()
                        val repo = GuardianRepository.getInstance(app)
                        val rule = if (ruleId.isNotBlank()) repo.db.scheduleDao().getById(ruleId) else null
                        if (rule != null && rule.isEnabled && ScheduleUtils.isRuleActiveNow(rule)) {
                            val allowed = rule.targetsCsv.split(',').map { it.trim() }.filter { it.isNotBlank() }.toSet()
                            FocusEngine.startFocus(
                                context = app,
                                profile = rule.focusProfile.ifBlank { GuardianConstants.FOCUS_PROFILE_CUSTOM },
                                durationMinutes = rule.durationMinutes,
                                allowedPackages = allowed,
                                isStrict = rule.isStrict
                            )
                        }
                        GuardianScheduler.rescheduleAll(app)
                    }
                    GuardianConstants.ACTION_REFRESH_GUARDIAN -> {
                        GuardianScheduler.rescheduleAll(app)
                        StrikeModeEngine.evaluateStrike(app)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                pending.finish()
            }
        }
    }
}
