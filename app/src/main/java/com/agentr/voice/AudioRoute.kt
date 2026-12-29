package com.agentr.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.agentr.graph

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
     * from the microphone. It sounds on the device in use, or on the loudspeaker (never the earpiece). It lasts the whole
     * mode: nothing in it may leave or re-enter the call, since a Bluetooth headset goes silent while it switches.
     */
    fun enterCall(context: Context) {
        val am = context.getSystemService(AudioManager::class.java)
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        ReadAloud.callAudio = true
        requested = null
        routeCall(context)
    }

    /** Outputs without a microphone, so not in the selector: with the phone chosen, the voice still goes to them. */
    private val LISTEN_ONLY = setOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_HEARING_AID)

    /** Id of the output asked for in this call. */
    @Volatile private var requested: Int? = null

    /** Sends the call to the device in use ([AudioDevices.current]). Again whenever that may have changed. */
    fun routeCall(context: Context) {
        val am = context.getSystemService(AudioManager::class.java)
        val device = context.applicationContext.graph.audioDevices.current()
        val outputs = am.availableCommunicationDevices
        val targets = listOfNotNull(
            outputs.firstOrNull { device.info != null && it.type == device.info.type && it.productName?.toString() == device.info.productName?.toString() },
            outputs.firstOrNull { it.type in LISTEN_ONLY },
            outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER },
        )
        // Compared with what was asked for, not with am.communicationDevice: while a Bluetooth link opens, Android still
        // answers the earpiece there. And asking twice for the same device restarts its link.
        if (targets.isEmpty() || targets.first().id == requested) return
        val set = targets.firstOrNull { am.setCommunicationDevice(it) }
        requested = set?.id
        VoiceTrace.mark("call_audio", "modo comunicación, elegido: ${device.label}, salida pedida: ${set?.productName} (tipo ${set?.type})")
    }

    /** Undoes [enterCall]. */
    fun exitCall(context: Context) {
        val am = context.getSystemService(AudioManager::class.java)
        ReadAloud.callAudio = false
        requested = null
        am.clearCommunicationDevice()
        am.mode = AudioManager.MODE_NORMAL
    }
}
