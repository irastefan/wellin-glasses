package io.wellin.glasses

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.random.Random

/** Faint green "code rain" behind the whole screen. 20 frames a second is enough for a background. */
class CodeRainView(context: Context) : android.view.View(context) {
  private val d = resources.displayMetrics.density
  private val cell = 16f * d
  private val trail = 14
  private val glyphs = "01{}[]<>/=;:λ#$*+wellin".toCharArray()
  private val rnd = Random(0x3DDC97)
  private val paint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textSize = 12f * d
        textAlign = Paint.Align.CENTER
      }
  private var cols = 0
  private var rows = 0
  private var heads = FloatArray(0)
  private var speeds = FloatArray(0)
  private var chars = CharArray(0)
  private var last = 0L

  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    cols = (w / cell).toInt() + 1
    rows = (h / cell).toInt() + 2
    heads = FloatArray(cols) { -rnd.nextFloat() * rows }
    speeds = FloatArray(cols) { 3f + rnd.nextFloat() * 7f }
    chars = CharArray(cols * rows) { glyphs[rnd.nextInt(glyphs.size)] }
  }

  override fun onDraw(canvas: Canvas) {
    val now = SystemClock.uptimeMillis()
    val dt = if (last == 0L) 0f else ((now - last) / 1000f).coerceAtMost(0.2f)
    last = now
    for (c in 0 until cols) {
      heads[c] += speeds[c] * dt
      if (heads[c] - trail > rows) {
        heads[c] = -rnd.nextFloat() * rows * 0.6f
        speeds[c] = 3f + rnd.nextFloat() * 7f
      }
      val head = heads[c].toInt()
      val x = c * cell + cell / 2
      for (k in 0 until trail) {
        val row = head - k
        if (row < 0 || row >= rows) continue
        val i = c * rows + row
        if (rnd.nextFloat() < 0.015f) chars[i] = glyphs[rnd.nextInt(glyphs.size)]
        paint.color = if (k == 0) 0x55A8F5D2 else ((34 * (trail - k) / trail) shl 24) or 0x0012B483
        canvas.drawText(chars, i, 1, x, row * cell, paint)
      }
    }
    if (isAttachedToWindow && isShown) postInvalidateDelayed(50)
  }
}

/** A terminal line: the text types itself out after [prefix], with a blinking block cursor. */
class TypeLine(context: Context, private val prefix: String = "> ") : TextView(context) {
  private var target: CharSequence = ""
  private var shown = 0
  private var cursorOn = true

  private val tick =
      object : Runnable {
        override fun run() {
          val typing = shown < target.length
          if (typing) {
            shown = minOf(target.length, shown + 2)
            cursorOn = true
          } else {
            cursorOn = !cursorOn
          }
          refresh()
          postDelayed(this, if (typing) 22L else 530L)
        }
      }

  fun type(text: CharSequence) {
    if (text.toString() == target.toString()) return
    target = text
    shown = 0
    refresh()
    restart()
  }

  private fun refresh() {
    text = prefix + target.subSequence(0, shown) + if (cursorOn) "▌" else " "
  }

  private fun restart() {
    if (!isAttachedToWindow) return
    removeCallbacks(tick)
    post(tick)
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    restart()
  }

  override fun onDetachedFromWindow() {
    removeCallbacks(tick)
    super.onDetachedFromWindow()
  }
}

/**
 * HUD frame around the last photo: corner brackets, a "frame.jpg" label, and a scan line that
 * reveals a new photo from top to bottom ([reveal]).
 */
class HudFrame(context: Context) : FrameLayout(context) {
  private val d = resources.displayMetrics.density
  private var revealAt = -1L
  private val bracket =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * d
        strokeCap = Paint.Cap.ROUND
        color = 0xFF3DDC97.toInt()
      }
  private val scan = Paint(Paint.ANTI_ALIAS_FLAG)
  private val label =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textSize = 10f * d
        color = 0xFF3DDC97.toInt()
      }
  private val pill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC0D1117.toInt() }

  init {
    setWillNotDraw(false)
  }

  fun reveal() {
    revealAt = SystemClock.uptimeMillis()
    invalidate()
  }

  override fun dispatchDraw(canvas: Canvas) {
    val w = width.toFloat()
    val h = height.toFloat()
    if (h <= 0f) return
    val p = if (revealAt < 0) 1f else ((SystemClock.uptimeMillis() - revealAt) / 1000f).coerceIn(0f, 1f)
    val y = h * p
    canvas.save()
    canvas.clipRect(0f, 0f, w, y)
    super.dispatchDraw(canvas)
    canvas.restore()

    if (p < 1f) {
      for (k in 0 until 8) {
        scan.color = (((220 / (k + 1)) shl 24) or 0x003DDC97)
        canvas.drawRect(0f, y - (k + 1) * 2f * d, w, y - k * 2f * d, scan)
      }
      postInvalidateOnAnimation()
    }

    val inset = 8f * d
    val len = 20f * d
    canvas.drawLine(inset, inset, inset + len, inset, bracket)
    canvas.drawLine(inset, inset, inset, inset + len, bracket)
    canvas.drawLine(w - inset, inset, w - inset - len, inset, bracket)
    canvas.drawLine(w - inset, inset, w - inset, inset + len, bracket)
    canvas.drawLine(inset, h - inset, inset + len, h - inset, bracket)
    canvas.drawLine(inset, h - inset, inset, h - inset - len, bracket)
    canvas.drawLine(w - inset, h - inset, w - inset - len, h - inset, bracket)
    canvas.drawLine(w - inset, h - inset, w - inset, h - inset - len, bracket)

    val text = "● frame.jpg"
    val tw = label.measureText(text)
    val top = inset + 8f * d
    canvas.drawRoundRect(inset + 8f * d, top, inset + 16f * d + tw, top + 18f * d, 6f * d, 6f * d, pill)
    canvas.drawText(text, inset + 12f * d, top + 13f * d, label)
  }
}
