package io.github.acidcoke.wwlauncher.listening

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.BatteryManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import io.github.acidcoke.wwlauncher.data.AppSettings
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import java.util.Calendar

/**
 * Optional conditions (plan §2): only while charging, only while the screen is on, pause
 * during calls, quiet hours. Media playback is deliberately not a condition: wake words
 * stay active over music (echo cancellation handles the phone's own playback).
 */
class ConditionMonitor(private val context: Context) {

    /** Why listening should pause right now, or null. */
    fun blockReason(settings: Flow<AppSettings>): Flow<String?> =
        combine(settings, charging(), screenOn(), inCall(), ticker()) { s, charging, screen, call, _ ->
            when {
                s.onlyWhileCharging && !charging -> "only while charging"
                s.onlyWhileScreenOn && !screen -> "the screen is off"
                s.pauseDuringCalls && call -> "a call is active"
                s.quietHoursEnabled && inQuietHours(s.quietHoursStartMinute, s.quietHoursEndMinute, minuteOfDay()) -> "quiet hours"
                else -> null
            }
        }.distinctUntilChanged()

    private fun charging(): Flow<Boolean> = broadcastFlow(
        IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        },
        initial = {
            val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            (sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        },
    ) { it.action == Intent.ACTION_POWER_CONNECTED }

    private fun screenOn(): Flow<Boolean> = broadcastFlow(
        IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        },
        initial = { context.getSystemService(PowerManager::class.java).isInteractive },
    ) { it.action == Intent.ACTION_SCREEN_ON }

    private fun inCall(): Flow<Boolean> = flow {
        val am = context.getSystemService(AudioManager::class.java)
        while (true) {
            emit(am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION)
            delay(3000)
        }
    }.distinctUntilChanged()

    private fun ticker(): Flow<Unit> = flow {
        while (true) {
            emit(Unit)
            delay(30_000)
        }
    }

    private fun broadcastFlow(filter: IntentFilter, initial: () -> Boolean, map: (Intent) -> Boolean): Flow<Boolean> = callbackFlow {
        trySend(initial())
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                trySend(map(intent))
            }
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        awaitClose { context.unregisterReceiver(receiver) }
    }.distinctUntilChanged()

    companion object {
        fun minuteOfDay(): Int = Calendar.getInstance().let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }

        /** Quiet hours may wrap past midnight (22:00–07:00). */
        fun inQuietHours(start: Int, end: Int, now: Int): Boolean = when {
            start == end -> false
            start < end -> now in start until end
            else -> now >= start || now < end
        }
    }
}
