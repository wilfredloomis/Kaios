package com.kaios.runner.runtime

/** Translates Android and on-screen keypad input into KaiOS-compatible key phases. */
class KeyboardHandler(private val runtime: GeckoViewRuntime) {

    data class KaiKey(val key: String)

    private val pressedKeys = linkedSetOf<String>()

    fun keyForSoftLeft() = KaiKey("SoftLeft")
    fun keyForSoftRight() = KaiKey("SoftRight")
    fun keyForCenter() = KaiKey("Enter")
    fun keyForDpadUp() = KaiKey("ArrowUp")
    fun keyForDpadDown() = KaiKey("ArrowDown")
    fun keyForDpadLeft() = KaiKey("ArrowLeft")
    fun keyForDpadRight() = KaiKey("ArrowRight")
    fun keyForBack() = KaiKey("Backspace")
    fun keyForEndCall() = KaiKey("EndCall")

    fun keyForDigit(digit: Char): KaiKey? = when (digit) {
        in '0'..'9', '*', '#' -> KaiKey(digit.toString())
        else -> null
    }

    fun press(key: KaiKey, repeat: Boolean = false) {
        if (repeat) {
            if (key.key !in pressedKeys) return
        } else if (!pressedKeys.add(key.key)) {
            return
        }
        runtime.sendKeyEvent(key.key, "down", repeat)
    }

    fun release(key: KaiKey) {
        if (!pressedKeys.remove(key.key)) return
        runtime.sendKeyEvent(key.key, "up", false)
    }

    fun releaseAll() {
        val keys = pressedKeys.toList()
        pressedKeys.clear()
        keys.forEach { runtime.sendKeyEvent(it, "up", false) }
    }

    fun tap(key: KaiKey) {
        press(key)
        release(key)
    }

    fun injectSoftLeft() = tap(keyForSoftLeft())
    fun injectSoftRight() = tap(keyForSoftRight())
    fun injectCenter() = tap(keyForCenter())
    fun injectDpadUp() = tap(keyForDpadUp())
    fun injectDpadDown() = tap(keyForDpadDown())
    fun injectDpadLeft() = tap(keyForDpadLeft())
    fun injectDpadRight() = tap(keyForDpadRight())
    fun injectBack() = tap(keyForBack())
    fun injectEndCall() = tap(keyForEndCall())
    fun injectDigit(digit: Char) = keyForDigit(digit)?.let(::tap) ?: Unit
}
