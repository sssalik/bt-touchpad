package com.example.bttouchpad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Жесты:
 *  1 палец — курсор; тап — ЛКМ; два пальца тап — ПКМ; три пальца тап — СКМ;
 *  два пальца движение — прокрутка; тап и сразу удержание — перетаскивание.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class TouchpadView(ctx: Context, private val hid: HidController) : View(ctx) {

    var sensitivity = 2.0f
    var scrollSpeed = 1.0f

    private val density = resources.displayMetrics.density
    private val lastX = HashMap<Int, Float>()
    private val lastY = HashMap<Int, Float>()
    private val startX = HashMap<Int, Float>()
    private val startY = HashMap<Int, Float>()

    private var gestureStart = 0L
    private var maxTouches = 0
    private var maxDistDp = 0f
    private var dragging = false
    private var lastTapUp = 0L
    private var showHint = true

    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF6A6A6A.toInt()
        textSize = 15 * density
        textAlign = Paint.Align.CENTER
    }
    private val hint = listOf(
        "Один палец — курсор",
        "Тап — левый клик",
        "Тап двумя пальцами — правый клик",
        "Два пальца — прокрутка",
        "Тап и сразу вести — перетаскивание",
    )

    init {
        setBackgroundColor(0xFF181818.toInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!showHint) return
        val lh = hintPaint.textSize * 1.6f
        var y = height / 2f - lh * (hint.size - 1) / 2f
        for (line in hint) {
            canvas.drawText(line, width / 2f, y, hintPaint)
            y += lh
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (showHint) { showHint = false; invalidate() }
                lastX.clear(); lastY.clear(); startX.clear(); startY.clear()
                gestureStart = e.eventTime
                maxTouches = 1
                maxDistDp = 0f
                track(e, e.actionIndex)
                if (e.eventTime - lastTapUp < 300) {
                    dragging = true
                    lastTapUp = 0
                    hid.setButton(HidController.BTN_LEFT, true)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                track(e, e.actionIndex)
                maxTouches = max(maxTouches, e.pointerCount)
            }
            MotionEvent.ACTION_MOVE -> handleMove(e)
            MotionEvent.ACTION_POINTER_UP -> {
                val id = e.getPointerId(e.actionIndex)
                lastX.remove(id); lastY.remove(id)
            }
            MotionEvent.ACTION_UP -> finish(e.eventTime, cancelled = false)
            MotionEvent.ACTION_CANCEL -> finish(e.eventTime, cancelled = true)
        }
        return true
    }

    private fun track(e: MotionEvent, index: Int) {
        val id = e.getPointerId(index)
        val x = e.getX(index)
        val y = e.getY(index)
        lastX[id] = x; lastY[id] = y
        startX[id] = x; startY[id] = y
    }

    private fun handleMove(e: MotionEvent) {
        var sumDx = 0f
        var sumDy = 0f
        var count = 0
        for (i in 0 until e.pointerCount) {
            val id = e.getPointerId(i)
            val lx = lastX[id] ?: continue
            val ly = lastY[id] ?: continue
            val x = e.getX(i)
            val y = e.getY(i)
            sumDx += x - lx
            sumDy += y - ly
            lastX[id] = x; lastY[id] = y
            val sx = startX[id] ?: x
            val sy = startY[id] ?: y
            maxDistDp = max(maxDistDp, hypot(x - sx, y - sy) / density)
            count++
        }
        if (count == 0) return

        val dxDp = sumDx / count / density
        val dyDp = sumDy / count / density

        if (e.pointerCount == 1) {
            // Нелинейное ускорение: медленно — точно, быстро — далеко.
            val speed = hypot(dxDp, dyDp)
            val accel = 0.6f + min(speed, 25f) / 25f * 1.6f
            hid.move(dxDp * sensitivity * accel, dyDp * sensitivity * accel)
        } else {
            // Естественная прокрутка, как на тачпаде ноутбука.
            hid.scroll(dyDp / 20f * scrollSpeed, -dxDp / 20f * scrollSpeed)
        }
    }

    private fun finish(time: Long, cancelled: Boolean) {
        if (dragging) {
            hid.setButton(HidController.BTN_LEFT, false)
            dragging = false
        } else if (!cancelled && maxDistDp < 8f && time - gestureStart < 300) {
            when (maxTouches) {
                1 -> { hid.click(HidController.BTN_LEFT); lastTapUp = time }
                2 -> { hid.click(HidController.BTN_RIGHT); lastTapUp = 0 }
                3 -> { hid.click(HidController.BTN_MIDDLE); lastTapUp = 0 }
            }
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        lastX.clear(); lastY.clear()
    }
}
