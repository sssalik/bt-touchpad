package com.example.bttouchpad

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

@SuppressLint("MissingPermission", "ClickableViewAccessibility", "SetTextI18n")
class MainActivity : Activity() {

    private lateinit var link: HidLink
    private var classic: HidController? = null
    private var ble: BleHidController? = null

    private lateinit var status: TextView
    private lateinit var topBar: LinearLayout
    private lateinit var content: LinearLayout
    private lateinit var pad: TouchpadView
    private lateinit var kb: EditText
    private lateinit var cornerLeft: View
    private lateinit var cornerRight: View
    private var resettingKb = false

    // Блокировка жестов
    private var locked = false
    private var leftHeld = false
    private var rightHeld = false
    private val handler = Handler(Looper.getMainLooper())
    private val unlockRunnable = Runnable { unlock() }
    private val pinCheckRunnable = Runnable { checkPinned() }
    private var pinCheckPending = false

    private val prefs get() = getSharedPreferences("bt_touchpad", Context.MODE_PRIVATE)
    private val density get() = resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = 0xFF1C1C1C.toInt()
        window.navigationBarColor = 0xFF1C1C1C.toInt()
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        val onStatus: (String) -> Unit = { msg -> runOnUiThread { status.text = msg } }
        link = if (prefs.getBoolean("ble", true)) {
            BleHidController(this, onStatus).also { ble = it }
        } else {
            HidController(this, onStatus).also { classic = it }
        }
        setContentView(buildUi())

        pad.sensitivity = prefs.getFloat("sens", 2.0f)
        pad.scrollSpeed = prefs.getFloat("scroll", 1.0f)

        if (hasPermissions()) startHid() else requestBtPermissions()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        link.stop()
        super.onDestroy()
    }

    // ---------------- разрешения и запуск ----------------

    private val neededPermissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        else emptyArray()

    private fun hasPermissions() = neededPermissions.all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestBtPermissions() = requestPermissions(neededPermissions, 1)

    override fun onRequestPermissionsResult(code: Int, perms: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (hasPermissions()) startHid()
        else status.text = "Нужно разрешение «Устройства поблизости»"
    }

    private fun startHid() {
        if (!link.bluetoothEnabled) {
            status.text = "Включите Bluetooth"
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 2)
            return
        }
        link.start()
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 2 && link.bluetoothEnabled) link.start()
    }

    // ---------------- интерфейс ----------------

    private fun buildUi(): View {
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF111111.toInt())
        }

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF1C1C1C.toInt())
            setPadding(dp(10), dp(6), dp(6), dp(6))
        }
        status = TextView(this).apply {
            setTextColor(0xFFDDDDDD.toInt())
            textSize = 14f
            maxLines = 2
            text = "Запуск…"
        }
        topBar.addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(barButton("ПК") { showConnectDialog() })
        topBar.addView(barButton("🔒") { lock() })
        topBar.addView(barButton("⌨") { toggleKeyboard() })
        topBar.addView(barButton("⚙") { showSettings() })

        kb = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            alpha = 0f
            isCursorVisible = false
            setText(" ")
            setSelection(1)
        }
        setupKeyboardInput()
        topBar.addView(kb, LinearLayout.LayoutParams(1, 1))

        content.addView(topBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)))

        pad = TouchpadView(this, link)
        content.addView(pad, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF1C1C1C.toInt())
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        buttons.addView(mouseButton("ЛКМ", HidController.BTN_LEFT), weighted())
        buttons.addView(mouseButton("СКМ", HidController.BTN_MIDDLE), weighted(0.6f))
        buttons.addView(mouseButton("ПКМ", HidController.BTN_RIGHT), weighted())
        content.addView(buttons, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(76)))

        // Поверх тачпада — две почти невидимые кнопки разблокировки в верхних углах.
        val root = FrameLayout(this)
        root.isMotionEventSplittingEnabled = true
        root.addView(content, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        cornerLeft = cornerButton(isLeft = true)
        cornerRight = cornerButton(isLeft = false)
        root.addView(cornerLeft, FrameLayout.LayoutParams(dp(64), dp(64), Gravity.TOP or Gravity.START).apply {
            setMargins(dp(6), dp(6), 0, 0)
        })
        root.addView(cornerRight, FrameLayout.LayoutParams(dp(64), dp(64), Gravity.TOP or Gravity.END).apply {
            setMargins(0, dp(6), dp(6), 0)
        })
        return root
    }

    private fun weighted(w: Float = 1f) =
        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, w).apply {
            setMargins(dp(4), 0, dp(4), 0)
        }

    private fun rounded(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = 12 * density
    }

    private fun barButton(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 17f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        background = rounded(0xFF333333.toInt())
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { setMargins(dp(4), 0, 0, 0) }
    }

    private fun mouseButton(label: String, mask: Int) = TextView(this).apply {
        text = label
        textSize = 15f
        setTextColor(0xFFDDDDDD.toInt())
        gravity = Gravity.CENTER
        background = rounded(0xFF2A2A2A.toInt())
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.background = rounded(0xFF444444.toInt())
                    link.setButton(mask, true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.background = rounded(0xFF2A2A2A.toInt())
                    link.setButton(mask, false)
                }
            }
            true
        }
    }

    // ---------------- блокировка жестов ----------------

    private val cornerIdle = 0x12FFFFFF
    private val cornerPressed = 0x40FFFFFF

    private fun cornerButton(isLeft: Boolean) = View(this).apply {
        background = rounded(cornerIdle)
        visibility = View.GONE
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { v.background = rounded(cornerPressed); setCornerHeld(isLeft, true) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.background = rounded(cornerIdle); setCornerHeld(isLeft, false)
                }
            }
            true
        }
    }

    private fun setCornerHeld(isLeft: Boolean, held: Boolean) {
        if (isLeft) leftHeld = held else rightHeld = held
        handler.removeCallbacks(unlockRunnable)
        // Обе кнопки зажаты одновременно 2 секунды — разблокируем.
        if (locked && leftHeld && rightHeld) handler.postDelayed(unlockRunnable, 2000)
    }

    private fun lock() {
        if (!link.isConnected) {
            Toast.makeText(this, "Сначала подключитесь к ПК", Toast.LENGTH_SHORT).show()
            return
        }
        if (kb.hasFocus()) toggleKeyboard()
        locked = true
        topBar.visibility = View.GONE
        cornerLeft.visibility = View.VISIBLE
        cornerRight.visibility = View.VISIBLE
        hideSystemBars()
        try { startLockTask() } catch (_: Exception) {}
        content.post { updateGestureExclusion() }
        handler.removeCallbacks(pinCheckRunnable)
        pinCheckPending = true
        handler.postDelayed(pinCheckRunnable, 15000)
        Toast.makeText(
            this, "Заблокировано. Разблокировать: зажмите оба верхних угла на 2 секунды", Toast.LENGTH_LONG,
        ).show()
    }

    private fun unlock() {
        if (!locked) return
        locked = false
        leftHeld = false; rightHeld = false
        handler.removeCallbacks(unlockRunnable)
        handler.removeCallbacks(pinCheckRunnable)
        try {
            if (lockTaskState() != ActivityManager.LOCK_TASK_MODE_NONE) stopLockTask()
        } catch (_: Exception) {
        }
        showSystemBars()
        topBar.visibility = View.VISIBLE
        cornerLeft.visibility = View.GONE
        cornerRight.visibility = View.GONE
        cornerLeft.background = rounded(cornerIdle)
        cornerRight.background = rounded(cornerIdle)
        if (Build.VERSION.SDK_INT >= 29) content.systemGestureExclusionRects = emptyList()
        content.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        Toast.makeText(this, "Разблокировано", Toast.LENGTH_SHORT).show()
    }

    private fun lockTaskState(): Int =
        getSystemService(ActivityManager::class.java)?.lockTaskModeState ?: ActivityManager.LOCK_TASK_MODE_NONE

    private fun checkPinned() {
        if (!pinCheckPending) return
        pinCheckPending = false
        if (locked && lockTaskState() == ActivityManager.LOCK_TASK_MODE_NONE) {
            AlertDialog.Builder(this)
                .setTitle("Закрепление не включилось")
                .setMessage(
                    "Шторка и кнопка «Домой» сейчас не заблокированы.\n\n" +
                        "Включите в настройках телефона «Закрепление приложений» " +
                        "(обычно: Настройки → Безопасность → Закрепление приложений), " +
                        "потом разблокируйте и снова нажмите 🔒. " +
                        "Когда телефон спросит «Закрепить приложение?», согласитесь.",
                )
                .setPositiveButton("OK") { _, _ -> hideSystemBars() }
                .show()
        }
    }

    /** Края экрана, где Android не будет ловить жест «назад» (система разрешает максимум ~200dp на край). */
    private fun updateGestureExclusion() {
        if (Build.VERSION.SDK_INT < 29 || !locked) return
        val w = content.width
        val h = content.height
        if (w == 0 || h == 0) return
        val strip = dp(40)
        val len = dp(200)
        val top = (h - len) / 2
        content.systemGestureExclusionRects = listOf(
            Rect(0, top, strip, top + len),
            Rect(w - strip, top, w, top + len),
        )
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
        }
    }

    @Suppress("DEPRECATION")
    private fun showSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.show(WindowInsets.Type.systemBars())
        } else {
            window.decorView.systemUiVisibility = 0
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && locked) {
            hideSystemBars()
            content.post { updateGestureExclusion() }
            // Окно вернуло фокус (например, закрылся вопрос «Закрепить приложение?») — проверяем закрепление.
            if (pinCheckPending) {
                handler.removeCallbacks(pinCheckRunnable)
                handler.postDelayed(pinCheckRunnable, 700)
            }
        }
    }

    @Deprecated("Activity API")
    override fun onBackPressed() {
        if (locked) return // жест/кнопка «назад» заблокированы
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ---------------- подключение к ПК ----------------

    private fun showConnectDialog() {
        if (!hasPermissions()) { requestBtPermissions(); return }
        val b = ble
        if (b != null) { showBleDialog(b); return }
        val c = classic ?: return
        if (!c.registered) { startHid() }
        val devices = c.bondedDevices()
        val items = mutableListOf("➕ Новый ПК: сделать телефон видимым")
        items += devices.map { "💻 " + c.nameOf(it) }

        AlertDialog.Builder(this)
            .setTitle("Подключиться к ПК")
            .setItems(items.toTypedArray()) { _, which ->
                if (which == 0) makeDiscoverable(c) else c.connectTo(devices[which - 1])
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun showBleDialog(b: BleHidController) {
        if (!b.bluetoothEnabled) { startHid(); return }
        val name = b.phoneName
        AlertDialog.Builder(this)
            .setTitle("Виртуальная мышь")
            .setMessage(
                "1. Если этот телефон раньше был сопряжён с ПК — удалите его в Bluetooth на ПК.\n\n" +
                    "2. На ПК: Параметры → Bluetooth и устройства → Добавить устройство → Bluetooth.\n\n" +
                    "3. Выберите «$name» и подтвердите сопряжение на телефоне.\n\n" +
                    "Дальше ПК подключается сам, когда приложение открыто.",
            )
            .setPositiveButton("OK", null)
            .setNeutralButton("Сделать видимой снова") { _, _ -> b.restartAdvertising() }
            .show()
    }

    private fun makeDiscoverable(c: HidController) {
        val name = c.adapterName
        startActivity(
            Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 180),
        )
        AlertDialog.Builder(this)
            .setTitle("Сопряжение")
            .setMessage(
                "Телефон виден 3 минуты.\n\n" +
                    "На ПК: Параметры → Bluetooth и устройства → Добавить устройство → Bluetooth " +
                    "и выберите «$name».\n\n" +
                    "Подтвердите код на обоих устройствах. Это приложение должно оставаться открытым.",
            )
            .setPositiveButton("OK", null)
            .show()
    }

    // ---------------- клавиатура ----------------

    private fun toggleKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        if (kb.hasFocus()) {
            imm.hideSoftInputFromWindow(kb.windowToken, 0)
            kb.clearFocus()
        } else {
            kb.requestFocus()
            imm.showSoftInput(kb, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    // В поле всегда лежит пробел-маркер: если он исчез — был нажат Backspace.
    private fun setupKeyboardInput() {
        kb.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (resettingKb) return
                val v = s?.toString() ?: ""
                if (v.isEmpty()) {
                    link.pressKey(KeyMap.BACKSPACE)
                } else {
                    val typed = v.replaceFirst(" ", "")
                    if (typed.isNotEmpty()) link.typeText(typed)
                }
                resettingKb = true
                kb.setText(" ")
                kb.setSelection(1)
                resettingKb = false
            }
        })
        kb.setOnEditorActionListener { _, _, _ ->
            link.pressKey(KeyMap.ENTER)
            true
        }
        kb.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_ENTER -> { link.pressKey(KeyMap.ENTER); true }
                KeyEvent.KEYCODE_DEL -> if (kb.text.toString() == " ") {
                    // Поле не изменится, если курсор стоит в начале — шлём Backspace сами.
                    if (kb.selectionStart == 0) { link.pressKey(KeyMap.BACKSPACE); true } else false
                } else false
                else -> false
            }
        }
    }

    // ---------------- настройки ----------------

    private fun showSettings() {
        val prefs = prefs
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }

        fun slider(title: String, value: Float, max: Float, onChange: (Float) -> Unit) {
            val label = TextView(this).apply { textSize = 15f }
            fun render(v: Float) { label.text = "$title: ${"%.1f".format(v)}" }
            render(value)
            val bar = SeekBar(this).apply {
                this.max = ((max - 0.2f) * 10).toInt()
                progress = ((value - 0.2f) * 10).toInt()
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                        val v = 0.2f + p / 10f
                        render(v)
                        onChange(v)
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
            box.addView(label)
            box.addView(bar)
        }

        slider("Скорость курсора", pad.sensitivity, 6f) {
            pad.sensitivity = it
            prefs.edit().putFloat("sens", it).apply()
        }
        slider("Скорость прокрутки", pad.scrollSpeed, 4f) {
            pad.scrollSpeed = it
            prefs.edit().putFloat("scroll", it).apply()
        }

        val useBle = prefs.getBoolean("ble", true)
        val bleBox = CheckBox(this).apply {
            text = "Виртуальная мышь (Bluetooth LE)"
            textSize = 15f
            isChecked = useBle
        }
        val bleNote = TextView(this).apply {
            textSize = 12f
            text = "Выключите, если ПК не находит мышь: телефон будет подключаться по-старому, как телефон."
        }
        box.addView(bleBox)
        box.addView(bleNote)

        AlertDialog.Builder(this)
            .setTitle("Настройки")
            .setView(box)
            .setPositiveButton("Готово") { _, _ ->
                if (bleBox.isChecked != useBle) {
                    prefs.edit().putBoolean("ble", bleBox.isChecked).commit()
                    recreate() // перезапуск в новом режиме
                }
            }
            .show()
    }
}
