package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.infrared.RemoteControlDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteControlTargetNamesTest {
    private fun device(id: String, name: String) = RemoteControlDeviceInfo(id, name, "照明", null, "revision-$id", emptyList(), false)

    @Test fun onlyAShortNameInsideTheSameLongerOccurrenceIsShadowed() {
        val devices = listOf(device("generic", "照明"), device("bedroom", "寝室照明"))
        assertEquals(setOf("bedroom"), remoteControlExplicitNamedDeviceIds("寝室照明を全灯にして", devices))
        assertEquals(setOf("generic", "bedroom"), remoteControlExplicitNamedDeviceIds("照明と寝室照明をつけて", devices))
        assertEquals(setOf("generic", "bedroom"), remoteControlExplicitNamedDeviceIds("寝室照明と照明をつけて", devices))
    }

    @Test fun DuplicateFormalNamesRemainAmbiguousAndRepeatedOneDeviceDoesNotBecomeTwo() {
        val duplicates = listOf(device("one", "寝室照明"), device("two", "寝室照明"), device("generic", "照明"))
        assertEquals(setOf("one", "two"), remoteControlExplicitNamedDeviceIds("寝室照明をつけて", duplicates))
        val unique = listOf(device("one", "寝室照明"), device("generic", "照明"))
        assertEquals(setOf("one"), remoteControlExplicitNamedDeviceIds("寝室照明をつけて、寝室照明です", unique))
    }
}
