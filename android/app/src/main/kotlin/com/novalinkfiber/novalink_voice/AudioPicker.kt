package com.novalinkfiber.novalink_voice

/** Kinds of call audio device, in the order we choose them. Everything after PHONE is only ever picked by hand. */
enum class AudioKind { HEADPHONES, CAR, PHONE, WATCH, COMPUTER, SPEAKER }

data class AudioOption(val id: String, val kind: AudioKind)

/**
 * Decides where call audio should start. Android treats every Bluetooth device alike, so it will
 * put a call on a watch when the headphones are off. No Android classes here, so it can be unit tested.
 *
 * It steps in when a call starts or is answered, and when a device connects or disconnects. After that
 * it leaves the route alone, so a choice made in Android's own sound menu sticks too.
 */
class AudioPicker {
    private var picked: String? = null        // what the person chose during this call
    private var seen: Set<String> = emptySet()
    private var windowEnd = 0L
    private var reached = false
    private var tries = 0

    fun newCall() { picked = null; seen = emptySet(); open(0L) }

    /** The call was just answered: Android may move the audio again in the next moments. */
    fun answered(now: Long) = open(now)

    fun userPicked(id: String) { picked = id }
    fun userCleared(now: Long) { picked = null; open(now) }

    private fun open(now: Long) { windowEnd = now + SETTLE_MS; reached = false; tries = 0 }

    fun best(options: List<AudioOption>): AudioOption? =
        options.filter { it.kind <= AudioKind.PHONE }.minByOrNull { it.kind }

    /** The id to switch to, or null to leave the audio where it is. */
    fun next(options: List<AudioOption>, currentId: String?, now: Long): String? {
        val ids = options.map { it.id }.toSet()
        if (ids != seen) { seen = ids; open(now) }
        if (picked != null && picked in ids) return null
        picked = null                         // the chosen device went away
        val current = options.firstOrNull { it.id == currentId } ?: return null
        val best = best(options) ?: return null
        if (current.kind == best.kind) { reached = true; return null }
        if (reached && now > windowEnd) return null
        if (tries >= MAX_TRIES) return null   // Android keeps saying no: don't fight it
        tries++
        return best.id
    }

    companion object {
        private const val SETTLE_MS = 3000L
        private const val MAX_TRIES = 4

        /** Bluetooth class of device -> kind. Watches that don't say so are caught by name. */
        fun bluetoothKind(name: String, deviceClass: Int?): AudioKind = when {
            deviceClass == 0x0704 || Regex("watch", RegexOption.IGNORE_CASE).containsMatchIn(name) -> AudioKind.WATCH
            deviceClass == 0x0420 || deviceClass == 0x0408 -> AudioKind.CAR    // car audio, hands-free kit
            deviceClass != null && deviceClass and 0x1F00 == 0x0100 -> AudioKind.COMPUTER
            else -> AudioKind.HEADPHONES
        }
    }
}
