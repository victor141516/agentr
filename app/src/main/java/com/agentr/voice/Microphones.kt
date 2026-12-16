package com.agentr.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

/**
 * The microphones connected right now and the one the user chose (AppSettings.microphone). The choice is kept as
 * "type|name" because device ids change on every reconnection; when it is not connected, the phone's own is used.
 */
object Microphones {
    data class Mic(val key: String, val label: String, val device: AudioDeviceInfo?) {
        val bluetooth: Boolean get() = device?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || device?.type == AudioDeviceInfo.TYPE_BLE_HEADSET
    }

    /** The phone's own microphone (no explicit device: Android picks it). */
    val phone = Mic("", "Micrófono del móvil", null)

    private val USEFUL = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_DOCK, AudioDeviceInfo.TYPE_BUS,
    )

    private fun key(d: AudioDeviceInfo) = "${d.type}|${d.productName}"

    private fun label(d: AudioDeviceInfo): String {
        val name = d.productName?.toString().orEmpty().trim()
        val kind = when (d.type) {
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Auriculares con cable"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth"
            AudioDeviceInfo.TYPE_BUS -> "Coche"
            else -> "Externo"
        }
        return if (name.isEmpty() || name == android.os.Build.MODEL) kind else "$name ($kind)"
    }

    /** The phone's microphone first, then every other input connected now (one entry per device). */
    fun available(context: Context): List<Mic> {
        val am = context.getSystemService(AudioManager::class.java)
        val others = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.type in USEFUL }
            .distinctBy(::key)
            .map { Mic(key(it), label(it), it) }
        return listOf(phone) + others
    }

    /** The chosen microphone if connected, else the phone's. */
    fun resolve(context: Context, chosen: String): Mic =
        if (chosen.isEmpty()) phone else available(context).firstOrNull { it.key == chosen } ?: phone
}
