package com.example.bttouchpad

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattCharacteristic.FORMAT_UINT8
import android.bluetooth.BluetoothGattCharacteristic.PERMISSION_READ
import android.bluetooth.BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED
import android.bluetooth.BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_NOTIFY
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_READ
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Виртуальная Bluetooth LE мышь + клавиатура (HID over GATT).
 * ПК добавляет её как обычную беспроводную мышь, а не как телефон.
 */
@SuppressLint("MissingPermission")
class BleHidController(
    private val ctx: Context,
    private val onStatus: (String) -> Unit,
) : HidLink {

    companion object {
        private fun uuid16(v: Int): UUID =
            UUID.fromString(String.format("%08X-0000-1000-8000-00805F9B34FB", v))

        val SVC_HID: UUID = uuid16(0x1812)
        val SVC_DIS: UUID = uuid16(0x180A)
        val SVC_BATTERY: UUID = uuid16(0x180F)
        val CH_HID_INFO: UUID = uuid16(0x2A4A)
        val CH_REPORT_MAP: UUID = uuid16(0x2A4B)
        val CH_CONTROL_POINT: UUID = uuid16(0x2A4C)
        val CH_REPORT: UUID = uuid16(0x2A4D)
        val CH_PROTOCOL_MODE: UUID = uuid16(0x2A4E)
        val CH_PNP_ID: UUID = uuid16(0x2A50)
        val CH_MANUFACTURER: UUID = uuid16(0x2A29)
        val CH_BATTERY_LEVEL: UUID = uuid16(0x2A19)
        val DESC_CCCD: UUID = uuid16(0x2902)
        val DESC_REPORT_REF: UUID = uuid16(0x2908)

        private const val REPORT_TYPE_INPUT = 1
        private const val KEY_LAST_HOST = "ble_last_host"
    }

    private val manager = ctx.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? = manager?.adapter
    private val prefs = ctx.getSharedPreferences("bt_touchpad", Context.MODE_PRIVATE)

    private var server: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertising = false
    @Volatile private var host: BluetoothDevice? = null
    @Volatile private var stopped = false

    private var mouseReport: BluetoothGattCharacteristic? = null
    private var keyboardReport: BluetoothGattCharacteristic? = null
    private val pendingServices = ArrayDeque<BluetoothGattService>()

    // Значения дескрипторов CCCD (включены ли уведомления) — по каждому дескриптору.
    private val descriptorValues = HashMap<BluetoothGattDescriptor, ByteArray>()

    // Все отправки — через один поток; следующую отправляем, только когда ушла предыдущая.
    private val sender = Executors.newSingleThreadExecutor()
    private val notifyDone = Semaphore(1)
    private val lock = Any()
    private var accX = 0f
    private var accY = 0f
    private var accWheel = 0f
    private var accPan = 0f
    private var buttons = 0
    private var flushQueued = false

    override val isConnected: Boolean get() = host != null
    override val bluetoothEnabled: Boolean get() = adapter?.isEnabled == true
    val phoneName: String get() = try { adapter?.name ?: "" } catch (e: SecurityException) { "" }

    // ---------------- запуск ----------------

    override fun start() {
        val a = adapter
        if (a == null) { onStatus("На телефоне нет Bluetooth"); return }
        if (!a.isEnabled) { onStatus("Включите Bluetooth"); return }
        if (server != null) return
        stopped = false
        if (!a.isMultipleAdvertisementSupported || a.bluetoothLeAdvertiser == null) {
            onStatus("Телефон не умеет быть BLE-мышью. ⚙ → выключите «Виртуальная мышь»")
            return
        }
        advertiser = a.bluetoothLeAdvertiser
        onStatus("BLE: запуск…")
        val s = manager?.openGattServer(ctx, gattCallback)
        if (s == null) { onStatus("BLE: не удалось открыть GATT-сервер"); return }
        server = s
        pendingServices.clear()
        pendingServices.add(buildHidService())
        pendingServices.add(buildDeviceInfoService())
        pendingServices.add(buildBatteryService())
        addNextService()
    }

    override fun stop() {
        stopped = true
        stopAdvertising()
        try {
            host?.let { server?.cancelConnection(it) }
            server?.close()
        } catch (_: Exception) {
        }
        server = null
        host = null
        sender.shutdownNow()
    }

    /** Повторно сделать мышь видимой для ПК (например, если сопряжение не удалось). */
    fun restartAdvertising() {
        if (server == null) { start(); return }
        stopAdvertising()
        startAdvertising()
    }

    private fun addNextService() {
        val svc = pendingServices.removeFirstOrNull()
        if (svc == null) {
            startAdvertising()
            return
        }
        if (server?.addService(svc) != true) onStatus("BLE: не удалось добавить сервис ${svc.uuid}")
    }

    // ---------------- сервисы ----------------

    private fun cccd() = BluetoothGattDescriptor(
        DESC_CCCD, BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED,
    ).also { descriptorValues[it] = byteArrayOf(0, 0) }

    private fun inputReport(id: Int): BluetoothGattCharacteristic {
        val c = BluetoothGattCharacteristic(
            CH_REPORT, PROPERTY_READ or PROPERTY_NOTIFY, PERMISSION_READ_ENCRYPTED,
        )
        c.addDescriptor(cccd())
        val ref = BluetoothGattDescriptor(DESC_REPORT_REF, BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED)
        descriptorValues[ref] = byteArrayOf(id.toByte(), REPORT_TYPE_INPUT.toByte())
        c.addDescriptor(ref)
        return c
    }

    private fun buildHidService(): BluetoothGattService {
        val svc = BluetoothGattService(SVC_HID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        // HID Information: версия 1.11, страна 0, флаги: удалённое пробуждение + нормально подключаемо.
        svc.addCharacteristic(BluetoothGattCharacteristic(CH_HID_INFO, PROPERTY_READ, PERMISSION_READ_ENCRYPTED))
        svc.addCharacteristic(BluetoothGattCharacteristic(CH_REPORT_MAP, PROPERTY_READ, PERMISSION_READ_ENCRYPTED))
        svc.addCharacteristic(
            BluetoothGattCharacteristic(CH_CONTROL_POINT, PROPERTY_WRITE_NO_RESPONSE, PERMISSION_WRITE_ENCRYPTED),
        )
        svc.addCharacteristic(
            BluetoothGattCharacteristic(
                CH_PROTOCOL_MODE, PROPERTY_READ or PROPERTY_WRITE_NO_RESPONSE,
                PERMISSION_READ_ENCRYPTED or PERMISSION_WRITE_ENCRYPTED,
            ),
        )
        mouseReport = inputReport(HidController.ID_MOUSE)
        keyboardReport = inputReport(HidController.ID_KEYBOARD)
        svc.addCharacteristic(mouseReport!!)
        svc.addCharacteristic(keyboardReport!!)
        return svc
    }

    private fun buildDeviceInfoService(): BluetoothGattService {
        val svc = BluetoothGattService(SVC_DIS, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        svc.addCharacteristic(BluetoothGattCharacteristic(CH_MANUFACTURER, PROPERTY_READ, PERMISSION_READ))
        svc.addCharacteristic(BluetoothGattCharacteristic(CH_PNP_ID, PROPERTY_READ, PERMISSION_READ))
        return svc
    }

    private fun buildBatteryService(): BluetoothGattService {
        val svc = BluetoothGattService(SVC_BATTERY, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val level = BluetoothGattCharacteristic(
            CH_BATTERY_LEVEL, PROPERTY_READ or PROPERTY_NOTIFY, PERMISSION_READ,
        )
        level.addDescriptor(
            BluetoothGattDescriptor(
                DESC_CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
            ).also { descriptorValues[it] = byteArrayOf(0, 0) },
        )
        svc.addCharacteristic(level)
        return svc
    }

    /** Значение характеристики для чтения ПК. */
    private fun valueOf(c: BluetoothGattCharacteristic): ByteArray = when (c.uuid) {
        CH_HID_INFO -> byteArrayOf(0x11, 0x01, 0x00, 0x03)
        CH_REPORT_MAP -> HidController.DESCRIPTOR
        CH_PROTOCOL_MODE -> byteArrayOf(1) // Report Protocol
        CH_MANUFACTURER -> "BT Touchpad".toByteArray()
        // PnP ID: источник USB-IF (2), VID 0x1209 (открытый), PID 0x0001, версия 1.0
        CH_PNP_ID -> byteArrayOf(0x02, 0x09, 0x12, 0x01, 0x00, 0x00, 0x01)
        CH_BATTERY_LEVEL -> byteArrayOf(100)
        CH_REPORT -> if (c === keyboardReport) ByteArray(8) else ByteArray(5)
        else -> ByteArray(0)
    }

    // ---------------- реклама (видимость для ПК) ----------------

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            advertising = true
            if (host == null) {
                onStatus("Мышь видна. На ПК: Bluetooth → Добавить устройство → «$phoneName»")
            }
        }

        override fun onStartFailure(errorCode: Int) {
            advertising = false
            val why = when (errorCode) {
                ADVERTISE_FAILED_DATA_TOO_LARGE -> "слишком длинное имя телефона"
                ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "занято другими приложениями"
                ADVERTISE_FAILED_ALREADY_STARTED -> "уже запущено"
                ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "телефон не поддерживает"
                else -> "внутренняя ошибка"
            }
            onStatus("BLE: не удалось стать видимым ($why, код $errorCode)")
        }
    }

    private fun startAdvertising() {
        val adv = advertiser ?: return
        if (stopped || advertising) return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(SVC_HID))
            .build()
        val scan = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()
        try {
            adv.startAdvertising(settings, data, scan, advertiseCallback)
        } catch (e: Exception) {
            onStatus("BLE: ошибка рекламы: ${e.message}")
        }
    }

    private fun stopAdvertising() {
        try { advertiser?.stopAdvertising(advertiseCallback) } catch (_: Exception) {}
        advertising = false
    }

    // ---------------- GATT ----------------

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onStatus("BLE: сервис ${service.uuid} не добавлен (код $status)")
            }
            addNextService()
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    // Сюда приходят и чужие BLE-устройства телефона (часы, наушники) —
                    // хозяином считаем только ПК, который уже был нашим хостом,
                    // или того, кто обратится к сервису мыши (см. claimHost).
                    if (host == null && device.address == prefs.getString(KEY_LAST_HOST, null)) {
                        claimHost(device)
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (host?.address == device.address) {
                        host = null
                        notifyDone.drainPermits(); notifyDone.release()
                        onStatus("Отключено (код $status). Мышь снова видна для ПК")
                        startAdvertising()
                    }
                }
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int, c: BluetoothGattCharacteristic,
        ) {
            val v = valueOf(c)
            respond(device, requestId, offset, v)
            if (c.service?.uuid == SVC_HID) claimHost(device)
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int, d: BluetoothGattDescriptor,
        ) {
            respond(device, requestId, offset, descriptorValues[d] ?: ByteArray(0))
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, c: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            // Режим протокола и Control Point (сон/пробуждение) нам не важны — просто подтверждаем.
            if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, d: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            if (value != null && d.uuid == DESC_CCCD) {
                descriptorValues[d] = value
                if (d.characteristic?.service?.uuid == SVC_HID) claimHost(device)
            }
            if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            releaseNotify()
        }
    }

    /** Разрешение на следующую отправку — не больше одного, даже если ответы пришли с опозданием. */
    private fun releaseNotify() {
        synchronized(notifyDone) {
            if (notifyDone.availablePermits() == 0) notifyDone.release()
        }
    }

    /** ПК обратился к сервису мыши — запоминаем его как хозяина. Чужие устройства не перехватывают мышь. */
    private fun claimHost(device: BluetoothDevice) {
        if (host != null) return
        host = device
        prefs.edit().putString(KEY_LAST_HOST, device.address).apply()
        // Держим соединение со своей стороны, чтобы Android его не разорвал.
        try { server?.connect(device, false) } catch (_: Exception) {}
        stopAdvertising()
        onStatus("Подключено: ${nameOf(device)}")
    }

    private fun respond(device: BluetoothDevice, requestId: Int, offset: Int, v: ByteArray) {
        // Описание мыши длиннее одного пакета: ПК дочитывает его частями со смещением.
        if (offset > v.size) {
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
            return
        }
        server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, v.copyOfRange(offset, v.size))
    }

    fun nameOf(d: BluetoothDevice): String =
        try { d.name ?: d.address } catch (e: SecurityException) { d.address }

    // Вызывается только из потока sender.
    private fun notify(c: BluetoothGattCharacteristic?, payload: ByteArray) {
        if (c == null) return
        val s = server ?: return
        val d = host ?: return
        // Ждём, пока уйдёт предыдущий отчёт, иначе отчёты теряются (и кнопка может «залипнуть»).
        notifyDone.tryAcquire(150, TimeUnit.MILLISECONDS)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                val r = s.notifyCharacteristicChanged(d, c, false, payload)
                if (r != BluetoothGatt.GATT_SUCCESS) releaseNotify()
            } else {
                @Suppress("DEPRECATION")
                c.value = payload
                @Suppress("DEPRECATION")
                if (!s.notifyCharacteristicChanged(d, c, false)) releaseNotify()
            }
        } catch (_: Exception) {
            releaseNotify()
        }
    }

    // ---------------- мышь ----------------

    override fun move(dx: Float, dy: Float) = accumulate { accX += dx; accY += dy }

    override fun scroll(wheel: Float, pan: Float) = accumulate { accWheel += wheel; accPan += pan }

    private inline fun accumulate(block: () -> Unit) {
        synchronized(lock) {
            block()
            if (!flushQueued) {
                flushQueued = true
                runSafe { flush() }
            }
        }
    }

    private fun runSafe(task: () -> Unit) {
        try { sender.execute(task) } catch (_: Exception) {}
    }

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
        runSafe { sendMouse(b, 0, 0, 0, 0) }
    }

    override fun click(mask: Int) {
        setButton(mask, true)
        setButton(mask, false)
    }

    private fun sendMouse(b: Int, x: Int, y: Int, w: Int, p: Int) {
        notify(mouseReport, byteArrayOf(b.toByte(), x.toByte(), y.toByte(), w.toByte(), p.toByte()))
    }

    // ---------------- клавиатура ----------------

    override fun typeText(text: String) {
        for (c in text) {
            val (mod, code) = KeyMap.lookup(c) ?: continue
            pressKey(code, mod)
        }
    }

    override fun pressKey(code: Int, mod: Int) {
        runSafe {
            notify(keyboardReport, byteArrayOf(mod.toByte(), 0, code.toByte(), 0, 0, 0, 0, 0))
            notify(keyboardReport, ByteArray(8))
        }
    }
}
