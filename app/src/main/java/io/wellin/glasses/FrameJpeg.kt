package io.wellin.glasses

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import com.meta.wearable.dat.camera.types.PhotoData
import java.io.ByteArrayInputStream
import android.graphics.Rect
import android.graphics.YuvImage
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The latest raw frame from the stream (a fallback when capturePhoto gives nothing). DAT delivers decoded frames as I420 (Y plane, then U, then V,
 * each chroma plane a quarter of Y) when `compressVideo` is false. Only the newest is kept: the
 * uploader takes it when its turn comes, older ones are simply overwritten.
 */
class LatestFrame {
  private var data = ByteArray(0)
  private var width = 0
  private var height = 0
  private var seq = 0L

  @Synchronized
  fun offer(buffer: java.nio.ByteBuffer, w: Int, h: Int) {
    val size = buffer.remaining()
    if (data.size != size) data = ByteArray(size)
    val pos = buffer.position()
    buffer.get(data, 0, size)
    buffer.position(pos)
    width = w
    height = h
    seq++
  }

  /** The newest frame in place (no copy): for the preview and the video recorder, on the collecting thread. */
  @Synchronized
  fun <T> read(block: (ByteArray, Int, Int) -> T): T? = if (seq == 0L) null else block(data, width, height)

  /** A copy of the frame if it is newer than [afterSeq]. */
  @Synchronized
  fun takeIfNewer(afterSeq: Long): Snapshot? =
      if (seq == 0L || seq == afterSeq) null else Snapshot(data.copyOf(), width, height, seq)

  class Snapshot(val i420: ByteArray, val width: Int, val height: Int, val seq: Long)
}

object FrameJpeg {
  const val MAX_SIDE = 1280
  const val QUALITY = 80

  /** I420 → JPEG, long side at most [MAX_SIDE]. Null when the buffer is not the size I420 needs. */
  fun encode(frame: LatestFrame.Snapshot): ByteArray? {
    val w = frame.width
    val h = frame.height
    val ySize = w * h
    val cSize = (w / 2) * (h / 2)
    if (w <= 0 || h <= 0 || frame.i420.size < ySize + 2 * cSize) return null

    // YuvImage takes NV21: the Y plane, then V and U interleaved.
    val nv21 = ByteArray(ySize + 2 * cSize)
    System.arraycopy(frame.i420, 0, nv21, 0, ySize)
    val uStart = ySize
    val vStart = ySize + cSize
    var o = ySize
    for (i in 0 until cSize) {
      nv21[o++] = frame.i420[vStart + i]
      nv21[o++] = frame.i420[uStart + i]
    }
    val out = ByteArrayOutputStream(256 * 1024)
    YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), QUALITY, out)
    val jpeg = out.toByteArray()
    if (max(w, h) <= MAX_SIDE) return jpeg
    return downscale(jpeg, w, h)
  }

  /** A photo from Stream.capturePhoto() → upright JPEG, long side at most [MAX_SIDE]. */
  fun fromPhoto(photo: PhotoData): ByteArray? {
    val bitmap =
        when (photo) {
          is PhotoData.Bitmap -> photo.bitmap
          is PhotoData.HEIC -> decodeUpright(photo.data)
        } ?: return null
    val scale = minOf(1f, MAX_SIDE.toFloat() / max(bitmap.width, bitmap.height))
    val out = ByteArrayOutputStream(256 * 1024)
    val scaled =
        if (scale < 1f) Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt(), (bitmap.height * scale).roundToInt(), true)
        else bitmap
    scaled.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
    if (scaled !== bitmap) scaled.recycle()
    return out.toByteArray()
  }

  /** A picture picked from the gallery (the test upload) → upright JPEG, long side at most [MAX_SIDE]. */
  fun fromImageBytes(bytes: ByteArray): ByteArray? {
    // A 100+ MP gallery photo would not fit in memory at full size: decode it already shrunk.
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
    val bitmap = decodeUpright(java.nio.ByteBuffer.wrap(bytes), sample) ?: return null
    val scale = minOf(1f, MAX_SIDE.toFloat() / max(bitmap.width, bitmap.height))
    val scaled =
        if (scale < 1f) Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt(), (bitmap.height * scale).roundToInt(), true)
        else bitmap
    val out = ByteArrayOutputStream(256 * 1024)
    scaled.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
    if (scaled !== bitmap) scaled.recycle()
    bitmap.recycle()
    return out.toByteArray()
  }

  /** HEIC from the glasses (and gallery JPEGs) keep their orientation in EXIF, which BitmapFactory ignores (as in the DAT sample). */
  private fun decodeUpright(data: java.nio.ByteBuffer, sampleSize: Int = 1): Bitmap? {
    val buffer = data.duplicate().apply { rewind() }
    val bytes = ByteArray(buffer.remaining())
    buffer.get(bytes)
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sampleSize }) ?: return null
    val orientation =
        try {
          ByteArrayInputStream(bytes).use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
        } catch (_: Exception) {
          ExifInterface.ORIENTATION_NORMAL
        }
    val m = Matrix()
    when (orientation) {
      ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
      ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
      ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
      ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
      ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
      ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
      ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
    }
    if (m.isIdentity) return bitmap
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true).also { if (it !== bitmap) bitmap.recycle() }
  }

  private fun downscale(jpeg: ByteArray, w: Int, h: Int): ByteArray {
    val scale = MAX_SIDE.toFloat() / max(w, h)
    val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
    val dst = Bitmap.createScaledBitmap(src, (w * scale).roundToInt(), (h * scale).roundToInt(), true)
    val out = ByteArrayOutputStream(256 * 1024)
    dst.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
    if (dst !== src) dst.recycle()
    src.recycle()
    return out.toByteArray()
  }
}
