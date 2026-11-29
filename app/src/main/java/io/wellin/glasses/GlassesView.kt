package io.wellin.glasses

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import kotlin.math.min
import kotlin.math.sin

/**
 * The animated glasses at the top of the screen, drawn on a Canvas (no image files).
 *
 * The frame draws itself on start, the lenses scroll a little code, and the picture follows the state:
 * offline (rose, still), asleep (slow breathing), linked (signal waves), vision on (a scan line and a
 * rotating reticle), and a white flash with the capture LED when a photo is taken ([flash]).
 */
class GlassesView(context: Context) : View(context) {

  enum class Mode(val label: String) {
    OFFLINE("offline"),
    SLEEP("sleep()"),
    LINKED("linked"),
    BOOT("booting"),
    SCAN("vision.on"),
    SNAP("snap!"),
  }

  var mode: Mode = Mode.OFFLINE
    set(value) {
      if (field != value) {
        field = value
        invalidate()
      }
    }

  /** A photo was just taken: white flash in the lenses and the capture LED. */
  fun flash() {
    flashAt = now()
    invalidate()
  }

  private val d = resources.displayMetrics.density
  private val bornAt = now()
  private var flashAt = -100_000L

  private val left = Path()
  private val right = Path()
  private val bridge = Path()
  private val temples = Path()
  private val parts = arrayOf(left, right, bridge, temples)
  private val lengths = FloatArray(parts.size)
  private val leftBox = RectF()
  private val rightBox = RectF()
  private val arcBox = RectF()
  private var bridgeTop = 0f
  private var tagY = 0f

  private val frame =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.4f * d
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
      }
  private val glow =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10f * d
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        maskFilter = BlurMaskFilter(9f * d, BlurMaskFilter.Blur.NORMAL)
      }
  private val lensFill = Paint(Paint.ANTI_ALIAS_FLAG)
  private val solid = Paint(Paint.ANTI_ALIAS_FLAG)
  private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
  private val code = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE }
  private val tag =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textSize = 11f * d
        letterSpacing = 0.12f
        textAlign = Paint.Align.CENTER
      }

  private val codeLines =
      arrayOf(
          "val look = glasses.snap()",
          "POST /v1/connector/glasses/frame",
          "if (claude.asks) shoot()",
          "0x3DDC97 // wellin green",
          "frame.upload(jpeg)",
          "HTTP/1.1 200 OK",
          "glasses_look() -> jpeg",
          "while (on) awaitLook()",
          "vision.idle < 15.min",
          "λ wellin --vision",
      )

  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    val cx = w / 2f
    var lensW = w * 0.3f
    var lensH = lensW * 0.74f
    val maxH = h * 0.56f
    if (lensH > maxH) {
      lensH = maxH
      lensW = lensH / 0.74f
    }
    val gap = lensW * 0.3f
    val cy = h * 0.42f
    leftBox.set(cx - gap / 2 - lensW, cy - lensH / 2, cx - gap / 2, cy + lensH / 2)
    rightBox.set(cx + gap / 2, cy - lensH / 2, cx + gap / 2 + lensW, cy + lensH / 2)

    // Wayfarer-ish lenses: tight top corners, round bottom.
    val rt = lensH * 0.16f
    val rb = lensH * 0.46f
    val radii = floatArrayOf(rt, rt, rt, rt, rb, rb, rb, rb)
    left.reset()
    left.addRoundRect(leftBox, radii, Path.Direction.CW)
    right.reset()
    right.addRoundRect(rightBox, radii, Path.Direction.CW)

    bridgeTop = cy - lensH * 0.5f
    bridge.reset()
    bridge.moveTo(leftBox.right, cy - lensH * 0.24f)
    bridge.quadTo(cx, bridgeTop - lensH * 0.12f, rightBox.left, cy - lensH * 0.24f)

    temples.reset()
    temples.moveTo(leftBox.left, leftBox.top + lensH * 0.14f)
    temples.lineTo(leftBox.left - lensW * 0.26f, leftBox.top + lensH * 0.02f)
    temples.lineTo(leftBox.left - lensW * 0.34f, leftBox.top + lensH * 0.12f)
    temples.moveTo(rightBox.right, rightBox.top + lensH * 0.14f)
    temples.lineTo(rightBox.right + lensW * 0.26f, rightBox.top + lensH * 0.02f)
    temples.lineTo(rightBox.right + lensW * 0.34f, rightBox.top + lensH * 0.12f)

    for (i in parts.indices) {
      val m = PathMeasure(parts[i], false)
      var len = 0f
      do {
        len += m.length
      } while (m.nextContour())
      lengths[i] = len
    }

    lensFill.shader =
        LinearGradient(0f, leftBox.top, 0f, leftBox.bottom, 0x5512B483, 0x10063B2E, Shader.TileMode.CLAMP)
    code.textSize = (lensH / 9f).coerceIn(6f * d, 9f * d)
    tagY = leftBox.bottom + (h - leftBox.bottom) * 0.62f
  }

  override fun onDraw(canvas: Canvas) {
    if (leftBox.isEmpty) return
    val t = now()
    val offline = mode == Mode.OFFLINE
    val accent = if (offline) ROSE else BRIGHT
    val breathe = 0.5f + 0.5f * sin(t / (if (mode == Mode.SLEEP) 1300.0 else 650.0)).toFloat()
    val boot = ease(((t - bornAt) / 1500f).coerceIn(0f, 1f))
    val flash = (1f - (t - flashAt) / 520f).coerceIn(0f, 1f)

    // Lenses: tinted glass, scrolling code, scan line, reticle, glint, flash.
    lens(canvas, left, leftBox, t, flash, 0)
    lens(canvas, right, rightBox, t, flash, 1)

    // The frame: a soft glow under a crisp line; on start it draws itself.
    val glowAlpha = if (offline) 40 else (70 + 80 * breathe).toInt()
    glow.color = withAlpha(accent, glowAlpha)
    frame.color = withAlpha(accent, if (offline) 170 else 255)
    for (i in parts.indices) {
      val effect = if (boot < 1f) DashPathEffect(floatArrayOf(lengths[i], lengths[i]), lengths[i] * (1f - boot)) else null
      glow.pathEffect = effect
      frame.pathEffect = effect
      canvas.drawPath(parts[i], glow)
      canvas.drawPath(parts[i], frame)
    }

    // Signal waves over the bridge while the glasses are reachable.
    if (mode == Mode.LINKED || mode == Mode.SCAN || mode == Mode.BOOT || mode == Mode.SNAP) {
      val cx = width / 2f
      val baseY = bridgeTop - 2f * d
      stroke.strokeWidth = 2f * d
      val period = if (mode == Mode.BOOT) 600f else 1400f
      for (i in 0 until 3) {
        val p = ((t / period) + i / 3f) % 1f
        val r = 6f * d + p * 24f * d
        stroke.color = withAlpha(BRIGHT, ((1f - p) * 190).toInt())
        arcBox.set(cx - r, baseY - r, cx + r, baseY + r)
        canvas.drawArc(arcBox, 235f, 70f, false, stroke)
      }
    }

    // The capture LED in the front corner: white while a photo is taken, like on the real glasses.
    val ledX = leftBox.left + 9f * d
    val ledY = leftBox.top - 1f * d
    val ledColor =
        when {
          flash > 0f || mode == Mode.SNAP -> 0xFFFFFFFF.toInt()
          offline -> withAlpha(ROSE, if ((t / 600) % 2 == 0L) 230 else 50)
          mode == Mode.SCAN -> withAlpha(BRIGHT, (120 + 135 * breathe).toInt())
          else -> withAlpha(BRIGHT, 70)
        }
    solid.shader = null
    solid.color = withAlpha(ledColor, 90)
    canvas.drawCircle(ledX, ledY, 6f * d, solid)
    solid.color = ledColor
    canvas.drawCircle(ledX, ledY, 2.6f * d, solid)

    // The state, as a tag with a blinking cursor.
    tag.color = withAlpha(accent, 220)
    val cursor = if ((t / 530) % 2 == 0L) "_" else " "
    canvas.drawText("[ " + mode.label + cursor + " ]", width / 2f, tagY, tag)

    if (isAttachedToWindow && isShown) postInvalidateOnAnimation()
  }

  private fun lens(canvas: Canvas, path: Path, box: RectF, t: Long, flash: Float, side: Int) {
    canvas.save()
    canvas.clipPath(path)
    canvas.drawRect(box, lensFill)

    // A few lines of code drifting up inside the glass.
    val speed =
        d * when (mode) {
          Mode.OFFLINE -> 0f
          Mode.SLEEP -> 5f
          Mode.LINKED -> 12f
          Mode.SCAN -> 26f
          Mode.BOOT, Mode.SNAP -> 70f
        }
    val lineH = code.textSize * 1.5f
    val total = lineH * codeLines.size
    val shift = (t / 1000f * speed) % total
    code.color = withAlpha(if (mode == Mode.OFFLINE) ROSE else GREEN, if (mode == Mode.OFFLINE) 45 else 90)
    var i = 0
    var y = box.top + lineH - shift
    while (y < box.bottom + lineH) {
      if (y > box.top - lineH) {
        canvas.drawText(codeLines[(i + side * 5) % codeLines.size], box.left + 6f * d, y, code)
      }
      y += lineH
      i++
    }

    // A scan line sweeping down while vision is on.
    if (mode == Mode.SCAN || mode == Mode.BOOT) {
      val period = if (mode == Mode.BOOT) 900f else 2200f
      val p = ((t + side * 350) % period.toLong()) / period
      val sy = box.top + p * box.height()
      stroke.strokeWidth = 1.5f * d
      for (k in 0 until 7) {
        stroke.color = withAlpha(BRIGHT, 200 / (k + 1))
        val ly = sy - k * 2.2f * d
        canvas.drawLine(box.left, ly, box.right, ly, stroke)
      }
    }

    // A rotating reticle in the middle of each lens.
    if (mode == Mode.SCAN || mode == Mode.SNAP) {
      val cx = box.centerX()
      val cy = box.centerY()
      val r = min(box.width(), box.height()) * (if (mode == Mode.SNAP) 0.18f else 0.24f)
      canvas.save()
      canvas.rotate(((t / 12) % 360).toFloat() * (if (side == 0) 1 else -1), cx, cy)
      stroke.strokeWidth = 1.6f * d
      stroke.color = withAlpha(BRIGHT, 200)
      arcBox.set(cx - r, cy - r, cx + r, cy + r)
      for (q in 0 until 4) canvas.drawArc(arcBox, q * 90f + 15f, 50f, false, stroke)
      canvas.restore()
      val c = r * 0.35f
      canvas.drawLine(cx - c, cy, cx + c, cy, stroke)
      canvas.drawLine(cx, cy - c, cx, cy + c, stroke)
    }

    // A glint sliding across the glass every few seconds.
    val glintPeriod = 4200L
    val gp = ((t + side * 160) % glintPeriod) / 900f
    if (gp < 1f && mode != Mode.OFFLINE) {
      val x = box.left - box.width() * 0.4f + gp * box.width() * 1.8f
      canvas.save()
      canvas.rotate(-24f, x, box.centerY())
      solid.shader = null
      solid.color = 0x22FFFFFF
      canvas.drawRect(x, box.top - box.height(), x + 10f * d, box.bottom + box.height(), solid)
      solid.color = 0x14FFFFFF
      canvas.drawRect(x + 14f * d, box.top - box.height(), x + 18f * d, box.bottom + box.height(), solid)
      canvas.restore()
    }

    if (flash > 0f) {
      solid.shader = null
      solid.color = withAlpha(0xFFFFFFFF.toInt(), (flash * 230).toInt())
      canvas.drawRect(box, solid)
    }
    canvas.restore()
  }

  private fun now() = SystemClock.uptimeMillis()

  private fun ease(x: Float) = 1f - (1f - x) * (1f - x) * (1f - x)

  private fun withAlpha(color: Int, alpha: Int) = (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

  private companion object {
    const val GREEN = 0xFF12B483.toInt()
    const val BRIGHT = 0xFF3DDC97.toInt()
    const val ROSE = 0xFFC98AA4.toInt()
  }
}
