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

    /**
     * Call-like audio for the conversation mode: the phone goes into communication mode and the agent's voice is
     * played as call audio, so the platform echo canceller (which uses the call path as its reference) can remove it
     * from the microphone. The earpiece is swapped for the loudspeaker; headsets keep their own route.
     */
    fun enterCall(context: Context) {
        val am = context.getSystemService(AudioManager::class.java)
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        val current = am.communicationDevice
        if (current == null || current.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) {
            am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?.let { am.setCommunicationDevice(it) }
        }
        ReadAloud.callAudio = true
        VoiceTrace.mark("call_audio", "modo comunicación, salida: ${am.communicationDevice?.productName} (tipo ${am.communicationDevice?.type})")
    }

    /** Undoes [enterCall]. */
    fun exitCall(context: Context) {
        val am = context.getSystemService(AudioManager::class.java)
        ReadAloud.callAudio = false
        am.clearCommunicationDevice()
        am.mode = AudioManager.MODE_NORMAL
    }

    /**
     * True when the microphone may hear the agent's voice: external speakers, and also the phone's own loudspeaker,
     * since the platform echo canceller does not reliably remove text-to-speech played on the media path.
     */
    fun echoRisk(context: Context): Boolean {
        if (external(context)) return true
        val am = context.getSystemService(AudioManager::class.java)
        val device = am.getAudioDevicesForAttributes(
            android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_ASSISTANT)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        ).firstOrNull()
        return device == null || device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE
    }
}
