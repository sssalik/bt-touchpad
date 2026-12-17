package com.example.bttouchpad

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import java.util.concurrent.Executors

/**
 * Телефон как Bluetooth HID-устройство (мышь + клавиатура).
 * ПК видит его как обычную Bluetooth-мышь, программа на ПК не нужна.
 */
@SuppressLint("MissingPermission")
class HidController(
    private val ctx: Context,
    private val onStatus: (String) -> Unit,
) : HidLink {
    companion object {
        const val BTN_LEFT = 1
        const val BTN_RIGHT = 2
        const val BTN_MIDDLE = 4

        const val ID_MOUSE = 1
        const val ID_KEYBOARD = 2
        private const val PREFS = "bt_touchpad"
        private const val KEY_LAST_HOST = "last_host"

        val DESCRIPTOR: ByteArray = intArrayOf(
            // ----- Мышь, Report ID 1: [кнопки, X, Y, колесо, гориз. прокрутка]
            0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x85, ID_MOUSE,
            0x09, 0x01, 0xA1, 0x00,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01,
            0x95, 0x03, 0x75, 0x01, 0x81, 0x02,
            0x95, 0x01, 0x75, 0x05, 0x81, 0x03,
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38,
            0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x03, 0x81, 0x06,
            0x05, 0x0C, 0x0A, 0x38, 0x02,
            0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x01, 0x81, 0x06,
            0xC0, 0xC0,
            // ----- Клавиатура, Report ID 2: [модификаторы, 0, 6 клавиш]
            0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x85, ID_KEYBOARD,
            0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01,
            0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
            0x95, 0x01, 0x75, 0x08, 0x81, 0x01,
            0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65,
            0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81, 0x00,
            0xC0,
        ).map { it.toByte() }.toByteArray()
    }

    private val adapter: BluetoothAdapter? =
        ctx.getSystemService(BluetoothManager::class.java)?.adapter
    private val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private var hid: BluetoothHidDevice? = null
    @Volatile private var host: BluetoothDevice? = null
    @Volatile var registered = false
        private set

    // Все отправки идут через один поток, чтобы сохранялся порядок отчётов.
    private val sender = Executors.newSingleThreadExecutor()
    private val lock = Any()
    private var accX = 0f
    private var accY = 0f
    private var accWheel = 0f
    private var accPan = 0f
    private var buttons = 0
    private var flushQueued = false

    override val isConnected: Boolean get() = host != null
    val adapterName: String get() = try { adapter?.name ?: "" } catch (e: SecurityException) { "" }
    override val bluetoothEnabled: Boolean get() = adapter?.isEnabled == true

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            this@HidController.registered = registered
            if (!registered) {
                host = null
                onStatus("HID не зарегистрирован")
                return
            }
            val last = prefs.getString(KEY_LAST_HOST, null)
            val target = pluggedDevice
                ?: last?.let { addr -> bondedDevices().firstOrNull { it.address == addr } }
            if (target != null) {
                onStatus("Подключение к ${nameOf(target)}…")
                hid?.connect(target)
            } else {
                onStatus("Готово. Добавьте телефон в Bluetooth на ПК")
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    host = device
                    prefs.edit().putString(KEY_LAST_HOST, device.address).apply()
                    onStatus("Подключено: ${nameOf(device)}")
                }
                BluetoothProfile.STATE_CONNECTING -> onStatus("Подключение к ${nameOf(device)}…")
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (host == null || host?.address == device.address) {
                        host = null
                        onStatus("Отключено. Нажмите «ПК», чтобы подключиться")
                    }
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            when (id.toInt()) {
                ID_MOUSE -> hid?.replyReport(device, type, id, ByteArray(5))
                ID_KEYBOARD -> hid?.replyReport(device, type, id, ByteArray(8))
                else -> hid?.reportError(device, BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID)
            }
        }

        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, data: ByteArray) {
            // Светодиоды клавиатуры и т.п. нам не нужны — просто подтверждаем.
            hid?.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS)
        }
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            val h = proxy as BluetoothHidDevice
            hid = h
            val sdp = BluetoothHidDeviceAppSdpSettings(
                "BT Touchpad", "Телефон как тачпад", "BtTouchpad",
                BluetoothHidDevice.SUBCLASS1_COMBO, DESCRIPTOR,
            )
            val ok = h.registerApp(sdp, null, null, ctx.mainExecutor, callback)
            if (!ok) onStatus("Не удалось зарегистрировать HID (телефон может не поддерживать)")
        }

        override fun onServiceDisconnected(profile: Int) {
            hid = null
            host = null
            registered = false
            onStatus("Bluetooth HID недоступен")
        }
    }

    override fun start() {
        val a = adapter
        if (a == null) { onStatus("На телефоне нет Bluetooth"); return }
        if (!a.isEnabled) { onStatus("Включите Bluetooth"); return }
        if (hid != null) return
        onStatus("Запуск…")
        val ok = a.getProfileProxy(ctx, profileListener, BluetoothProfile.HID_DEVICE)
        if (!ok) onStatus("Этот телефон не поддерживает режим Bluetooth-мыши")
    }

    override fun stop() {
        val h = hid ?: return
        try {
            host?.let { h.disconnect(it) }
            h.unregisterApp()
        } catch (_: Exception) {
        }
        adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, h)
        hid = null
        host = null
        registered = false
        sender.shutdownNow()
    }

    fun bondedDevices(): List<BluetoothDevice> =
        try { adapter?.bondedDevices?.toList() ?: emptyList() } catch (e: SecurityException) { emptyList() }

    fun nameOf(d: BluetoothDevice): String =
        try { d.name ?: d.address } catch (e: SecurityException) { d.address }

    fun connectTo(device: BluetoothDevice) {
        val h = hid ?: run { onStatus("HID ещё не готов"); return }
        host?.let { if (it.address != device.address) h.disconnect(it) }
        onStatus("Подключение к ${nameOf(device)}…")
        if (!h.connect(device)) onStatus("Не удалось начать подключение")
    }

    // ---------------- мышь ----------------

    override fun move(dx: Float, dy: Float) = accumulate { accX += dx; accY += dy }

    override fun scroll(wheel: Float, pan: Float) = accumulate { accWheel += wheel; accPan += pan }

    private inline fun accumulate(block: () -> Unit) {
        synchronized(lock) {
            block()
            if (!flushQueued) {
                flushQueued = true
                sender.execute { flush() }
            }
        }
    }

    /**
     * Отправляет накопленное движение. Если Bluetooth не успевает,
     * мелкие события сливаются в одно — курсор не «догоняет» очередь.
     */
    private fun flush() {
        while (true) {
            val x: Int; val y: Int; val w: Int; val p: Int; val b: Int
            synchronized(lock) {
                x = accX.toInt().coerceIn(-127, 127); accX -= x
                y = accY.toInt().coerceIn(-127, 127); accY -= y
                w = accWheel.toInt().coerceIn(-127, 127); accWheel -= w
                p = accPan.toInt().coerceIn(-127, 127); accPan -= p
                if (x == 0 && y == 0 && w == 0 && p == 0) {
                    flushQueued = false
                    return
                }
                b = buttons
            }
            sendMouse(b, x, y, w, p)
        }
    }

    override fun setButton(mask: Int, down: Boolean) {
        val b = synchronized(lock) {
            buttons = if (down) buttons or mask else buttons and mask.inv()
            buttons
        }
        sender.execute { sendMouse(b, 0, 0, 0, 0) }
    }

    override fun click(mask: Int) {
        setButton(mask, true)
        setButton(mask, false)
    }

    private fun sendMouse(b: Int, x: Int, y: Int, w: Int, p: Int) {
        val h = hid ?: return
        val d = host ?: return
        try {
            h.sendReport(d, ID_MOUSE, byteArrayOf(b.toByte(), x.toByte(), y.toByte(), w.toByte(), p.toByte()))
        } catch (_: SecurityException) {
        }
    }

    // ---------------- клавиатура ----------------

    override fun typeText(text: String) {
        for (c in text) {
            val (mod, code) = KeyMap.lookup(c) ?: continue
            pressKey(code, mod)
        }
    }

    override fun pressKey(code: Int, mod: Int) {
        sender.execute {
            sendKeyboard(mod, code)
            sendKeyboard(0, 0)
        }
    }

    private fun sendKeyboard(mod: Int, code: Int) {
        val h = hid ?: return
        val d = host ?: return
        try {
            h.sendReport(d, ID_KEYBOARD, byteArrayOf(mod.toByte(), 0, code.toByte(), 0, 0, 0, 0, 0))
        } catch (_: SecurityException) {
        }
    }
}
