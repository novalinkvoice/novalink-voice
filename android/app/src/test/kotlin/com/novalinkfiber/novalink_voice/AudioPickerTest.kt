package com.novalinkfiber.novalink_voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioPickerTest {
    private val buds = AudioOption("buds", AudioKind.HEADPHONES)
    private val car = AudioOption("car", AudioKind.CAR)
    private val phone = AudioOption("phone", AudioKind.PHONE)
    private val watch = AudioOption("watch", AudioKind.WATCH)
    private val spk = AudioOption("spk", AudioKind.SPEAKER)
    private fun p() = AudioPicker().apply { newCall() }

    @Test fun watchOnlyGoesToPhone() = assertEquals("phone", p().next(listOf(watch, spk, phone), "watch", 1))
    @Test fun computerIsNeverAutomatic() = assertEquals("phone", p().next(listOf(AudioOption("mac", AudioKind.COMPUTER), watch, spk, phone), "mac", 1))
    @Test fun orderIsHeadphonesCarPhone() {
        assertEquals("buds", p().next(listOf(watch, car, spk, phone, buds), "watch", 1))
        assertEquals("buds", p().next(listOf(watch, car, spk, phone, buds), "car", 1))
        assertEquals("car", p().next(listOf(watch, car, spk, phone), "watch", 1))
        assertNull(p().next(listOf(watch, car, spk, phone), "car", 1))
        assertNull(p().next(listOf(spk, phone), "phone", 1))
    }
    @Test fun pickedByHandSticks() {
        for (id in listOf("watch", "spk")) {
            val a = p(); a.next(listOf(watch, spk, phone), "phone", 1); a.userPicked(id)
            assertNull(a.next(listOf(watch, spk, phone), id, 2)); a.answered(3); assertNull(a.next(listOf(watch, spk, phone), id, 4))
        }
    }
    @Test fun androidMovesToWatchRightAfterAnswer() {
        val a = p(); assertNull(a.next(listOf(watch, spk, phone), "phone", 1)); a.answered(20_000)
        assertEquals("phone", a.next(listOf(watch, spk, phone), "watch", 20_500))
    }
    @Test fun laterChangeFromAndroidSoundMenuIsLeftAlone() {
        val a = p(); a.answered(0); assertNull(a.next(listOf(watch, spk, phone), "phone", 100))
        assertNull(a.next(listOf(watch, spk, phone), "spk", 60_000)); assertNull(a.next(listOf(watch, spk, phone), "watch", 61_000))
    }
    @Test fun headphonesDieMidCall() {
        val a = p(); assertNull(a.next(listOf(buds, watch, spk, phone), "buds", 1))
        assertEquals("phone", a.next(listOf(watch, spk, phone), "watch", 60_000))
    }
    @Test fun pickedDeviceDiesMidCall() {
        val a = p(); a.next(listOf(car, watch, spk, phone), "car", 1); a.userPicked("car")
        assertEquals("phone", a.next(listOf(watch, spk, phone), "watch", 60_000))
    }
    @Test fun headphonesConnectMidCall() {
        val a = p(); a.next(listOf(spk, phone), "phone", 1); assertEquals("buds", a.next(listOf(buds, spk, phone), "phone", 60_000))
    }
    @Test fun speakerOffGoesBackToBest() {
        val a = p(); a.next(listOf(watch, spk, phone), "phone", 1); a.userPicked("spk"); a.next(listOf(watch, spk, phone), "spk", 9_000)
        a.userCleared(60_000); assertEquals("phone", a.next(listOf(watch, spk, phone), "spk", 60_000))
    }
    @Test fun givesUpInsteadOfFighting() {
        val a = p(); val r = (1L..20L).mapNotNull { a.next(listOf(watch, spk, phone), "watch", it) }; assertEquals(4, r.size)
    }
    @Test fun newCallForgetsLastPick() {
        val a = p(); a.next(listOf(watch, spk, phone), "phone", 1); a.userPicked("watch"); a.newCall()
        assertEquals("phone", a.next(listOf(watch, spk, phone), "watch", 9_000))
    }
    @Test fun kinds() {
        val k = AudioPicker.Companion::bluetoothKind
        assertEquals(AudioKind.WATCH, k("My wearable", 0x0704)); assertEquals(AudioKind.WATCH, k("Google Pixel Watch 3", null))
        assertEquals(AudioKind.CAR, k("Car stereo", 0x0420)); assertEquals(AudioKind.CAR, k("Hands-free kit", 0x0408))
        assertEquals(AudioKind.HEADPHONES, k("Pixel Buds Pro", 0x0404)); assertEquals(AudioKind.HEADPHONES, k("WH-1000XM5", 0x0418))
        assertEquals(AudioKind.HEADPHONES, k("Mystery", null)); assertEquals(AudioKind.COMPUTER, k("Office laptop", 0x010C))
    }
}
