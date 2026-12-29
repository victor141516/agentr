package com.agentr.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceMemoryTest {
    private val phone = ""
    private fun DeviceMemory.now(vararg keys: String) = update(keys.toList())
    private fun DeviceMemory.used(inCar: Boolean = false) = current(inCar)

    @Test fun newDeviceIsUsedAndComesBack() {
        val m = DeviceMemory().now("airpods")
        assertEquals("airpods", m.used())
        assertEquals(phone, m.now().used())
        assertEquals("airpods", m.now().now("airpods").used())
    }

    @Test fun deviceLeftForThePhoneIsIgnoredUntilChosen() {
        val m = DeviceMemory().now("airpods").choose(phone)
        assertEquals(phone, m.used())
        val back = m.now().now("airpods")
        assertEquals(phone, back.used())
        assertEquals("airpods", back.choose("airpods").now().now("airpods").used())
    }

    // Víctor's example: AirPods connected but on the phone; the Sony were in use the last time they were connected.
    @Test fun eachDeviceHasItsOwnMemory() {
        val m = DeviceMemory().now("sony").now().now("airpods").choose(phone).now("airpods", "sony")
        assertEquals("sony", m.used())
        assertEquals(phone, m.now("airpods").used())
    }

    @Test fun choosingThePhoneDoesNotTouchTheAbsentOnes() {
        val m = DeviceMemory().now("car").now().now("airpods").choose(phone)
        assertEquals("car", m.now("car").used())
    }

    @Test fun theLatestConnectedWins() {
        assertEquals("b", DeviceMemory().now("a").now("a", "b").used())
        assertEquals("a", DeviceMemory().now("b").now("a", "b").used())
        // Picking one leaves the others connected out.
        assertEquals("a", DeviceMemory().now("a").now("a", "b").choose("a").used())
    }

    @Test fun inTheCarTheCarWinsUnlessIgnored() {
        val m = DeviceMemory().now("car").startedInCar(listOf("car")).now("car", "airpods")
        assertEquals("airpods", m.used())
        assertEquals("car", m.used(inCar = true))
        // Two candidates: nothing to learn, and what was known stays.
        assertEquals("car", m.startedInCar(listOf("car", "airpods")).car)
        assertEquals("airpods", m.choose("airpods").used(inCar = true))
    }
}
