package com.agentr.voice

import kotlinx.serialization.Serializable

/**
 * What the app remembers of each external audio device (headset, car…), by key. Pure rules, unit-tested; [AudioDevices]
 * feeds them. The phone itself is the empty key.
 */
@Serializable
data class DeviceMemory(
    /** Devices the user moved away from while they were connected: ignored until chosen by hand. The rest are used. */
    val ignored: Set<String> = emptySet(),
    /** Devices connected now, the latest one last. */
    val connected: List<String> = emptyList(),
    /** The car, learned when Android Auto starts a conversation. */
    val car: String = "",
) {
    /** The devices connected now are [now]: one that was not there before counts as the latest. */
    fun update(now: Collection<String>): DeviceMemory =
        copy(connected = connected.filter { it in now } + now.filter { it !in connected }.distinct())

    /** The user picked [key]: it is used from now on, and the others connected at this moment are not. */
    fun choose(key: String): DeviceMemory = copy(ignored = ignored + connected - key)

    /** The device to use: in the car, the car's own; otherwise the latest one connected that is not ignored. */
    fun current(inCar: Boolean): String {
        val usable = connected.filter { it !in ignored }
        return if (inCar && car in usable) car else usable.lastOrNull().orEmpty()
    }

    /** Android Auto started a conversation: with a single candidate connected, that is the car. */
    fun startedInCar(candidates: List<String>): DeviceMemory =
        candidates.singleOrNull()?.let { copy(car = it) } ?: this
}
