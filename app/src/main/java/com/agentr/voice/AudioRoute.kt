package com.agentr.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

/** Where the phone's media audio goes right now. */
object AudioRoute {
    private val EXTERNAL = setOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_BLE_BROADCAST,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY,
        AudioDeviceInfo.TYPE_AUX_LINE,
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_LINE_DIGITAL,
        AudioDeviceInfo.TYPE_BUS, // Android Auto projection / car audio
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX,
    )

    /**
     * True when speech plays through speakers the phone's echo canceller cannot model (car, Bluetooth, USB…), so the
     * microphone will hear the agent's own voice. Headsets with their own mic are included: harmless, they just lose
     * barge-in.
     */
    fun external(context: Context): Boolean {
        val am = context.getSystemService(AudioManager::class.java)
        val device = am.getAudioDevicesForAttributes(
            android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_ASSISTANT)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        ).firstOrNull()
        return device?.type in EXTERNAL || com.agentr.car.CarMode.active
    }
}
