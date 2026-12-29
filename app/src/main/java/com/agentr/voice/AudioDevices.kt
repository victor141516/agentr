package com.agentr.voice

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.agentr.car.CarMode
import com.agentr.core.AppJson

/**
 * The audio device used by dictation (its microphone) and the conversation mode (microphone and voice): the phone or a
 * headset, car… with a microphone. Remembers for each one whether the user wants it ([DeviceMemory]), so it is taken
 * again when it reconnects. Devices are kept as "type|name", because their ids change on every connection.
 */
class AudioDevices(context: Context) {
    /** [info]: its microphone; null for the phone (Android picks it). */
    data class Device(val key: String, val label: String, val info: AudioDeviceInfo?) {
        val bluetooth: Boolean get() = info?.type in BLUETOOTH
    }

    private val am = context.getSystemService(AudioManager::class.java)
    private val prefs = context.getSharedPreferences("audio_devices", Context.MODE_PRIVATE)
    private var memory = prefs.getString(KEY, null)
        ?.let { runCatching { AppJson.decodeFromString(DeviceMemory.serializer(), it) }.getOrNull() } ?: DeviceMemory()

    private val phone = Device("", "Móvil", null)

    /** Follows connections from now on, to know which device came last. */
    fun start() = am.registerAudioDeviceCallback(
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) { available() }
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) { available() }
        },
        Handler(Looper.getMainLooper()),
    )

    /** The phone first, then every other device with a microphone connected now. */
    @Synchronized
    fun available(): List<Device> {
        val others = am.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.type in USEFUL }.distinctBy(::key)
            .map { Device(key(it), label(it), it) }
        save(memory.update(others.map { it.key }))
        return listOf(phone) + others
    }

    /** The one to use now. */
    @Synchronized
    fun current(): Device {
        val devices = available()
        val key = memory.current(CarMode.active)
        return devices.firstOrNull { it.key == key } ?: phone
    }

    /** The user picked [device] in the selector. */
    @Synchronized
    fun choose(device: Device) {
        available()
        save(memory.choose(device.key))
    }

    /** Android Auto is starting a conversation. */
    @Synchronized
    fun startedInCar() = save(memory.startedInCar(available().filter { it.bluetooth || it.info?.type == AudioDeviceInfo.TYPE_BUS }.map { it.key }))

    private fun save(next: DeviceMemory) {
        if (next == memory) return
        memory = next
        prefs.edit().putString(KEY, AppJson.encodeToString(DeviceMemory.serializer(), next)).apply()
    }

    private fun key(d: AudioDeviceInfo) = "${d.type}|${d.productName}"

    private fun label(d: AudioDeviceInfo): String {
        val name = d.productName?.toString().orEmpty().trim()
        val kind = when (d.type) {
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Auriculares con cable"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB"
            in BLUETOOTH -> "Bluetooth"
            AudioDeviceInfo.TYPE_BUS -> "Coche"
            else -> "Externo"
        }
        return if (name.isEmpty() || name == android.os.Build.MODEL) kind else "$name ($kind)"
    }

    private companion object {
        const val KEY = "memory"
        val BLUETOOTH = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET)
        val USEFUL = BLUETOOTH + setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL,
            AudioDeviceInfo.TYPE_DOCK, AudioDeviceInfo.TYPE_BUS,
        )
    }
}
