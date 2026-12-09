package com.example.javacursor

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.content.Context
import android.graphics.*
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.*
import android.view.accessibility.AccessibilityEvent
import kotlin.math.abs

/**
 * ТЕСТОВЫЙ ПРОТОТИП.
 * Левая кнопка "M" включает/выключает режим тачпада.
 * Тачпад: движение пальца двигает курсор (относительно).
 *  - короткий тап        -> клик в точке курсора
 *  - удержание ~0.45 c   -> долгое нажатие в точке курсора (проба "ПКМ")
 *  - тап и сразу снова   -> перетаскивание: второй палец ведёт курсор, отпускание = drop
 *    зажатие (<0.3 c)       (первый тап тоже отправит клик)
 */
class CursorService : AccessibilityService() {

    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private var screenW = 0
    private var screenH = 0
    private var density = 1f

    private lateinit var padView: View
    private lateinit var cursorView: CursorView
    private lateinit var toggleView: View
    private lateinit var padParams: WindowManager.LayoutParams

    private var padOn = false
    private var cx = 0f
    private var cy = 0f
    private val speed = 1.6f          // чувствительность тачпада
    private val tapSlop get() = 12 * density
    private val longPressMs = 450L
    private val doubleTapMs = 300L

    // состояние текущего касания
    private var lastX = 0f
    private var lastY = 0f
    private var startX = 0f
    private var startY = 0f
    private var moved = false
    private var longFired = false
    private var lastTapUp = 0L
    private var dragMode = false

    // состояние перетаскивания
    private var dragStroke: StrokeDescription? = null
    private var dragLastX = 0f
    private var dragLastY = 0f
    private var dragReady = false
    private var dragEnding = false

    private val longPressRunnable = Runnable {
        longFired = true
        val p = Path().apply { moveTo(cx, cy) }
        dispatchGesture(
            GestureDescription.Builder().addStroke(StrokeDescription(p, 0, 600)).build(),
            null, null
        )
    }

    override fun onServiceConnected() {
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        density = dm.density
        cx = screenW / 2f
        cy = screenH / 2f

        val base = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        // 1) тачпад (снизу): полноэкранный, прозрачный
        padView = View(this)
        padParams = WindowManager.LayoutParams(
            screenW, screenH, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            base or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        padView.setOnTouchListener { _, e -> onPadTouch(e); true }
        wm.addView(padView, padParams)

        // 2) курсор: полноэкранный, не принимает касания
        cursorView = CursorView(this, 3f * density)
        cursorView.visibility = View.INVISIBLE
        val cp = WindowManager.LayoutParams(
            screenW, screenH, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            base or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        wm.addView(cursorView, cp)

        // 3) кнопка включения
        val size = (48 * density).toInt()
        toggleView = object : View(this) {
            val paint = Paint().apply { textSize = 22 * density; isAntiAlias = false }
            override fun onDraw(c: Canvas) {
                paint.color = if (padOn) 0xFF55AA55.toInt() else 0xFF8B8B8B.toInt()
                c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
                paint.color = Color.BLACK
                c.drawText("M", width / 2f - 8 * density, height / 2f + 8 * density, paint)
            }
        }
        toggleView.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_UP) { setPad(!padOn); v.invalidate() }
            true
        }
        val tp = WindowManager.LayoutParams(
            size, size, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            base, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
        wm.addView(toggleView, tp)
    }

    private fun setPad(on: Boolean) {
        padOn = on
        padParams.flags = if (on) padParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        else padParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        wm.updateViewLayout(padView, padParams)
        cursorView.visibility = if (on) View.VISIBLE else View.INVISIBLE
        cursorView.setPos(cx, cy)
    }

    private fun onPadTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = e.x; lastY = e.y; startX = e.x; startY = e.y
                moved = false; longFired = false
                dragMode = System.currentTimeMillis() - lastTapUp < doubleTapMs
                if (dragMode) startDrag() else handler.postDelayed(longPressRunnable, longPressMs)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!moved && (abs(e.x - startX) > tapSlop || abs(e.y - startY) > tapSlop)) {
                    moved = true
                    handler.removeCallbacks(longPressRunnable)
                }
                if (moved || dragMode) {
                    cx = (cx + (e.x - lastX) * speed).coerceIn(0f, screenW - 1f)
                    cy = (cy + (e.y - lastY) * speed).coerceIn(0f, screenH - 1f)
                    cursorView.setPos(cx, cy)
                    if (dragMode) flushDrag()
                }
                lastX = e.x; lastY = e.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                if (dragMode) {
                    endDrag(); dragMode = false; lastTapUp = 0
                } else {
                    if (!moved && !longFired && e.actionMasked == MotionEvent.ACTION_UP) {
                        tap(); lastTapUp = System.currentTimeMillis()
                    } else lastTapUp = 0
                }
            }
        }
    }

    private fun tap() {
        val p = Path().apply { moveTo(cx, cy) }
        dispatchGesture(
            GestureDescription.Builder().addStroke(StrokeDescription(p, 0, 50)).build(),
            null, null
        )
    }

    // ---- перетаскивание через continueStroke ----
    private fun startDrag() {
        dragLastX = cx; dragLastY = cy; dragReady = false; dragEnding = false
        val p = Path().apply { moveTo(cx, cy) }
        val s = StrokeDescription(p, 0, 10, true)
        dragStroke = s
        dispatchGesture(GestureDescription.Builder().addStroke(s).build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) { dragReady = true; flushDrag() }
                override fun onCancelled(g: GestureDescription?) { resetDrag() }
            }, null)
    }

    private fun flushDrag() {
        val prev = dragStroke ?: return
        if (!dragReady) return
        if (!dragEnding && cx == dragLastX && cy == dragLastY) return
        val p = Path().apply { moveTo(dragLastX, dragLastY); lineTo(cx, cy) }
        val next = prev.continueStroke(p, 0, 10, !dragEnding)
        dragLastX = cx; dragLastY = cy
        if (dragEnding) {
            dragStroke = null
            dispatchGesture(GestureDescription.Builder().addStroke(next).build(), null, null)
            resetDrag()
        } else {
            dragStroke = next
            dragReady = false
            dispatchGesture(GestureDescription.Builder().addStroke(next).build(),
                object : GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription?) { dragReady = true; flushDrag() }
                    override fun onCancelled(g: GestureDescription?) { resetDrag() }
                }, null)
        }
    }

    private fun endDrag() { dragEnding = true; flushDrag() }

    private fun resetDrag() { dragStroke = null; dragReady = false; dragEnding = false }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        if (::wm.isInitialized) {
            runCatching { wm.removeView(padView) }
            runCatching { wm.removeView(cursorView) }
            runCatching { wm.removeView(toggleView) }
        }
    }
}

/** Пиксельная стрелка в стиле Java: белая заливка, чёрная обводка, без сглаживания. */
class CursorView(ctx: Context, private val scale: Float) : View(ctx) {
    private var px = 0f
    private var py = 0f
    private val paint = Paint().apply { isAntiAlias = false; isFilterBitmap = false }

    // '#' чёрный, '.' белый
    private val art = arrayOf(
        "#...........",
        "##..........",
        "#.#.........",
        "#..#........",
        "#...#.......",
        "#....#......",
        "#.....#.....",
        "#......#....",
        "#.......#...",
        "#........#..",
        "#.........#.",
        "#......#####",
        "#...#..#....",
        "#..#.#..#...",
        "#.#..#..#...",
        "##....#..#..",
        "#.....#..#..",
        ".......##...",
    )

    fun setPos(x: Float, y: Float) { px = x; py = y; invalidate() }

    override fun onDraw(c: Canvas) {
        // белую заливку красим там, где '.' внутри контура (между чёрными пикселями строки)
        for (r in art.indices) {
            val row = art[r]
            val first = row.indexOf('#')
            val last = row.lastIndexOf('#')
            if (first < 0) continue
            for (i in first..last) {
                val ch = row[i]
                paint.color = if (ch == '#') Color.BLACK else Color.WHITE
                if (ch == '#' || (i in first..last && ch == '.')) {
                    c.drawRect(px + i * scale, py + r * scale,
                        px + (i + 1) * scale, py + (r + 1) * scale, paint)
                }
            }
        }
    }
}
