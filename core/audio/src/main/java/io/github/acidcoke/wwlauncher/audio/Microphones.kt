package io.github.acidcoke.wwlauncher.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/** An input device as shown in settings (plan §14.1). */
data class MicrophoneInfo(
    val id: Int,
    val type: Int,
    val productName: String,
) {
    /** Stable across reconnects (device ids change): type + product name. */
    val key: String get() = keyOf(type, productName)

    val kind: Kind get() = kindOf(type)

    enum class Kind(val label: String) {
        BUILT_IN("Built-in microphone"),
        WIRED("Wired headset"),
        USB("USB microphone"),
        BLUETOOTH_SCO("Bluetooth headset"),
        BLUETOOTH_LE("Bluetooth LE headset / hearing aid"),
        OTHER("Other input"),
    }

    /** Classic Bluetooth headsets need the "call" profile, often only 8 kHz (see the warning in settings). */
    val needsSco: Boolean get() = kind == Kind.BLUETOOTH_SCO

    companion object {
        fun keyOf(type: Int, productName: String) = "$type:$productName"

        fun kindOf(type: Int): Kind = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> Kind.BUILT_IN
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_LINE_ANALOG -> Kind.WIRED
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> Kind.USB
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> Kind.BLUETOOTH_SCO
            BLE_HEADSET -> Kind.BLUETOOTH_LE
            else -> Kind.OTHER
        }

        /** AudioDeviceInfo.TYPE_BLE_HEADSET (API 31). */
        const val BLE_HEADSET = 26

        fun of(d: AudioDeviceInfo) = MicrophoneInfo(d.id, d.type, d.productName?.toString().orEmpty())
    }
}

object Microphones {
    private val ignoredTypes = setOf(
        AudioDeviceInfo.TYPE_TELEPHONY,
        AudioDeviceInfo.TYPE_FM_TUNER,
        AudioDeviceInfo.TYPE_TV_TUNER,
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX,
        // AudioDeviceInfo.TYPE_ECHO_REFERENCE (API 30): not a microphone.
        28,
    )

    fun list(context: Context): List<MicrophoneInfo> {
        val am = context.getSystemService(AudioManager::class.java)
        return am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.isSource && it.type !in ignoredTypes }
            .map { MicrophoneInfo.of(it) }
            .distinctBy { it.key }
    }

    fun find(context: Context, key: String?): AudioDeviceInfo? {
        if (key == null) return null
        val am = context.getSystemService(AudioManager::class.java)
        return am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { MicrophoneInfo.of(it).key == key }
    }

    fun builtIn(context: Context): AudioDeviceInfo? {
        val am = context.getSystemService(AudioManager::class.java)
        return am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
    }

    /** Routes a classic Bluetooth headset's microphone (SCO). Returns false if not possible. */
    @Suppress("DEPRECATION")
    fun enableSco(context: Context, device: AudioDeviceInfo): Boolean {
        val am = context.getSystemService(AudioManager::class.java)
        return if (Build.VERSION.SDK_INT >= 31) {
            val target = am.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && it.address == device.address
            } ?: am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            target != null && am.setCommunicationDevice(target)
        } else {
            am.startBluetoothSco()
            am.isBluetoothScoOn = true
            true
        }
    }

    @Suppress("DEPRECATION")
    fun disableSco(context: Context) {
        val am = context.getSystemService(AudioManager::class.java)
        if (Build.VERSION.SDK_INT >= 31) {
            am.clearCommunicationDevice()
        } else {
            am.isBluetoothScoOn = false
            am.stopBluetoothSco()
        }
    }
}
