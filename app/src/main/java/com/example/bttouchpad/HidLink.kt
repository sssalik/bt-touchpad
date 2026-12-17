package com.example.bttouchpad

/** Общее для двух способов связи с ПК: классический Bluetooth HID и виртуальная BLE-мышь. */
interface HidLink {
    val isConnected: Boolean
    val bluetoothEnabled: Boolean
    fun start()
    fun stop()
    fun move(dx: Float, dy: Float)
    fun scroll(wheel: Float, pan: Float)
    fun setButton(mask: Int, down: Boolean)
    fun click(mask: Int)
    fun typeText(text: String)
    fun pressKey(code: Int, mod: Int = 0)
}
