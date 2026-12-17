package com.example.bttouchpad

/**
 * Символ -> (модификатор, HID-код клавиши).
 * Латиница печатается при английской раскладке на ПК,
 * кириллица — при русской (ЙЦУКЕН). Раскладку на ПК переключайте как обычно.
 */
object KeyMap {
    const val SHIFT = 0x02
    const val ENTER = 40
    const val ESC = 41
    const val BACKSPACE = 42
    const val TAB = 43

    private val map = HashMap<Char, Pair<Int, Int>>()

    init {
        for (i in 0 until 26) {
            map['a' + i] = 0 to 4 + i
            map['A' + i] = SHIFT to 4 + i
        }
        "1234567890".forEachIndexed { i, c -> map[c] = 0 to 30 + i }
        "!@#$%^&*()".forEachIndexed { i, c -> map[c] = SHIFT to 30 + i }
        map[' '] = 0 to 44
        map['\n'] = 0 to ENTER
        map['\t'] = 0 to TAB

        val codes = intArrayOf(45, 46, 47, 48, 49, 51, 52, 53, 54, 55, 56)
        "-=[]\\;'`,./".forEachIndexed { i, c -> map[c] = 0 to codes[i] }
        "_+{}|:\"~<>?".forEachIndexed { i, c -> map[c] = SHIFT to codes[i] }

        val ru = "йцукенгшщзхъфывапролджэячсмитьбюё"
        val en = "qwertyuiop[]asdfghjkl;'zxcvbnm,.`"
        ru.forEachIndexed { i, c ->
            val code = map.getValue(en[i]).second
            map[c] = 0 to code
            map[c.uppercaseChar()] = SHIFT to code
        }
    }

    fun lookup(c: Char): Pair<Int, Int>? = map[c]
}
