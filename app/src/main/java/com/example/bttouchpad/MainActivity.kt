package com.example.bttouchpad

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

@SuppressLint("MissingPermission", "ClickableViewAccessibility", "SetTextI18n")
class MainActivity : Activity() {

    private lateinit var hid: HidController
    private lateinit var status: TextView
    private lateinit var pad: TouchpadView
    private lateinit var kb: EditText
    private var resettingKb = false

    private val density get() = resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = 0xFF1C1C1C.toInt()
        window.navigationBarColor = 0xFF1C1C1C.toInt()

        hid = HidController(this) { msg -> runOnUiThread { status.text = msg } }
        setContentView(buildUi())

        val prefs = getSharedPreferences("bt_touchpad", Context.MODE_PRIVATE)
        pad.sensitivity = prefs.getFloat("sens", 2.0f)
        pad.scrollSpeed = prefs.getFloat("scroll", 1.0f)

        if (hasPermissions()) startHid() else requestBtPermissions()
    }

    override fun onDestroy() {
        hid.stop()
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
        if (!hid.bluetoothEnabled) {
            status.text = "Включите Bluetooth"
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 2)
            return
        }
        hid.start()
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 2 && hid.bluetoothEnabled) hid.start()
    }

    // ---------------- интерфейс ----------------

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF111111.toInt())
        }

        val bar = LinearLayout(this).apply {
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
        bar.addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(barButton("ПК") { showConnectDialog() })
        bar.addView(barButton("⌨") { toggleKeyboard() })
        bar.addView(barButton("⚙") { showSettings() })

        kb = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            alpha = 0f
            isCursorVisible = false
            setText(" ")
            setSelection(1)
        }
        setupKeyboardInput()
        bar.addView(kb, LinearLayout.LayoutParams(1, 1))

        root.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)))

        pad = TouchpadView(this, hid)
        root.addView(pad, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF1C1C1C.toInt())
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        buttons.addView(mouseButton("ЛКМ", HidController.BTN_LEFT), weighted())
        buttons.addView(mouseButton("СКМ", HidController.BTN_MIDDLE), weighted(0.6f))
        buttons.addView(mouseButton("ПКМ", HidController.BTN_RIGHT), weighted())
        root.addView(buttons, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(76)))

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
        setPadding(dp(14), dp(8), dp(14), dp(8))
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
                    hid.setButton(mask, true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.background = rounded(0xFF2A2A2A.toInt())
                    hid.setButton(mask, false)
                }
            }
            true
        }
    }

    // ---------------- подключение к ПК ----------------

    private fun showConnectDialog() {
        if (!hasPermissions()) { requestBtPermissions(); return }
        if (!hid.registered) { startHid() }
        val devices = hid.bondedDevices()
        val items = mutableListOf("➕ Новый ПК: сделать телефон видимым")
        items += devices.map { "💻 " + hid.nameOf(it) }

        AlertDialog.Builder(this)
            .setTitle("Подключиться к ПК")
            .setItems(items.toTypedArray()) { _, which ->
                if (which == 0) makeDiscoverable() else hid.connectTo(devices[which - 1])
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun makeDiscoverable() {
        val name = hid.adapterName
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
                    hid.pressKey(KeyMap.BACKSPACE)
                } else {
                    val typed = v.replaceFirst(" ", "")
                    if (typed.isNotEmpty()) hid.typeText(typed)
                }
                resettingKb = true
                kb.setText(" ")
                kb.setSelection(1)
                resettingKb = false
            }
        })
        kb.setOnEditorActionListener { _, _, _ ->
            hid.pressKey(KeyMap.ENTER)
            true
        }
        kb.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_ENTER -> { hid.pressKey(KeyMap.ENTER); true }
                KeyEvent.KEYCODE_DEL -> if (kb.text.toString() == " ") {
                    // Поле не изменится, если курсор стоит в начале — шлём Backspace сами.
                    if (kb.selectionStart == 0) { hid.pressKey(KeyMap.BACKSPACE); true } else false
                } else false
                else -> false
            }
        }
    }

    // ---------------- настройки ----------------

    private fun showSettings() {
        val prefs = getSharedPreferences("bt_touchpad", Context.MODE_PRIVATE)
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

        AlertDialog.Builder(this)
            .setTitle("Настройки")
            .setView(box)
            .setPositiveButton("Готово", null)
            .show()
    }
}
