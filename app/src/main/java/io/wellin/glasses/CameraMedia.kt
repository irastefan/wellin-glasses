package io.wellin.glasses

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The live picture from the glasses while the camera preview is on (null when it is off). */
object GlassesPreview {
  private val _frame = MutableStateFlow<Bitmap?>(null)
  val frame: StateFlow<Bitmap?> = _frame.asStateFlow()

  // Two bitmaps in turn: the screen draws one while the next frame is written into the other.
  private val bitmaps = arrayOfNulls<Bitmap>(2)
  private var next = 0
  private var pixels = IntArray(0)

  /** I420 → ARGB, halved when the frame is large (the preview is small on the screen). */
  @Synchronized
  fun show(i420: ByteArray, w: Int, h: Int) {
    val step = if (maxOf(w, h) >= 1000) 2 else 1
    val ow = w / step
    val oh = h / step
    if (ow <= 0 || oh <= 0 || i420.size < w * h * 3 / 2) return
    if (pixels.size != ow * oh) pixels = IntArray(ow * oh)
    val ySize = w * h
    val cw = w / 2
    val vStart = ySize + cw * (h / 2)
    var o = 0
    for (y in 0 until oh) {
      val sy = y * step
      val yRow = sy * w
      val cRow = (sy / 2) * cw
      for (x in 0 until ow) {
        val sx = x * step
        val yy = (i420[yRow + sx].toInt() and 0xFF) - 16
        val u = (i420[ySize + cRow + sx / 2].toInt() and 0xFF) - 128
        val v = (i420[vStart + cRow + sx / 2].toInt() and 0xFF) - 128
        val c = 1192 * (if (yy < 0) 0 else yy)
        var r = (c + 1634 * v) shr 10
        var g = (c - 833 * v - 400 * u) shr 10
        var b = (c + 2066 * u) shr 10
        r = r.coerceIn(0, 255)
        g = g.coerceIn(0, 255)
        b = b.coerceIn(0, 255)
        pixels[o++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
      }
    }
    var bmp = bitmaps[next]
    if (bmp == null || bmp.width != ow || bmp.height != oh) {
      bmp = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
      bitmaps[next] = bmp
    }
    bmp!!.setPixels(pixels, 0, ow, 0, 0, ow, oh)
    next = 1 - next
    _frame.value = bmp
  }

  @Synchronized
  fun clear() {
    _frame.value = null
    bitmaps.fill(null)
    pixels = IntArray(0)
  }
}

/** Saves what the camera took to the phone's gallery: Pictures/Wellin Glasses and Movies/Wellin Glasses. */
object Gallery {
  private const val FOLDER = "Wellin Glasses"

  fun saveImage(context: Context, bytes: ByteArray, mime: String, ext: String): Uri? =
      insert(context, MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), Environment.DIRECTORY_PICTURES, mime, ext) { out ->
        out.write(bytes)
      }

  fun saveVideo(context: Context, file: File): Uri? =
      insert(context, MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), Environment.DIRECTORY_MOVIES, "video/mp4", "mp4") { out ->
        file.inputStream().use { it.copyTo(out) }
      }

  private fun insert(context: Context, collection: Uri, dir: String, mime: String, ext: String, write: (java.io.OutputStream) -> Unit): Uri? {
    val resolver = context.contentResolver
    val values =
        ContentValues().apply {
          put(MediaStore.MediaColumns.DISPLAY_NAME, "wellin-glasses-${System.currentTimeMillis()}.$ext")
          put(MediaStore.MediaColumns.MIME_TYPE, mime)
          put(MediaStore.MediaColumns.RELATIVE_PATH, "$dir/$FOLDER")
          put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
    val uri = resolver.insert(collection, values) ?: return null
    return try {
      resolver.openOutputStream(uri)?.use(write) ?: throw IllegalStateException("no output stream")
      resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
      uri
    } catch (e: Exception) {
      Log.e(TAG, "gallery save failed", e)
      resolver.delete(uri, null, null)
      null
    }
  }
}

/**
 * Glasses video → H.264 MP4 (no sound: the glasses stream has none). Frames come as I420 from the DAT
 * stream; each one is copied into the encoder's input image, whatever plane layout the phone's encoder uses.
 */
class VideoRecorder(val file: File, private val srcWidth: Int, private val srcHeight: Int, fps: Int) {
  // The encoder wants even sizes.
  private val width = srcWidth and 1.inv()
  private val height = srcHeight and 1.inv()
  private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
  private val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
  private val info = MediaCodec.BufferInfo()
  private var track = -1
  private var muxing = false
  private var finished = false
  private var frames = 0
  private val startNs = System.nanoTime()

  init {
    val format =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
          setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
          setInteger(MediaFormat.KEY_BIT_RATE, (width * height * 4).coerceAtLeast(1_000_000))
          setInteger(MediaFormat.KEY_FRAME_RATE, fps)
          setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
    try {
      codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      codec.start()
    } catch (e: Exception) {
      codec.release()
      muxer.release()
      throw e
    }
  }

  val elapsedMs: Long get() = (System.nanoTime() - startNs) / 1_000_000

  /** One frame. Frames of another size (the stream changed quality) are skipped. */
  @Synchronized
  fun encode(i420: ByteArray, w: Int, h: Int) {
    if (finished || w != srcWidth || h != srcHeight || i420.size < w * h * 3 / 2) return
    val index = codec.dequeueInputBuffer(10_000)
    if (index < 0) {
      drain(false)
      return
    }
    val image = codec.getInputImage(index)
    if (image == null) {
      codec.queueInputBuffer(index, 0, 0, 0, 0)
      return
    }
    val ySize = srcWidth * srcHeight
    val cSrcW = srcWidth / 2
    for (p in 0 until 3) {
      val plane = image.planes[p]
      val buf = plane.buffer
      val rs = plane.rowStride
      val ps = plane.pixelStride
      val pw = if (p == 0) width else width / 2
      val ph = if (p == 0) height else height / 2
      val srcStride = if (p == 0) srcWidth else cSrcW
      val srcStart = when (p) { 0 -> 0; 1 -> ySize; else -> ySize + cSrcW * (srcHeight / 2) }
      for (row in 0 until ph) {
        val s = srcStart + row * srcStride
        val d = row * rs
        if (ps == 1) {
          buf.position(d)
          buf.put(i420, s, pw)
        } else {
          for (col in 0 until pw) buf.put(d + col * ps, i420[s + col])
        }
      }
    }
    codec.queueInputBuffer(index, 0, width * height * 3 / 2, (System.nanoTime() - startNs) / 1000, 0)
    frames++
    drain(false)
  }

  /** Ends the file. True when it has at least one frame (worth saving). */
  @Synchronized
  fun finish(): Boolean {
    if (finished) return muxing
    finished = true
    try {
      val index = codec.dequeueInputBuffer(50_000)
      if (index >= 0) codec.queueInputBuffer(index, 0, 0, (System.nanoTime() - startNs) / 1000, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
      drain(true)
    } catch (e: Exception) {
      Log.w(TAG, "recorder finish", e)
    }
    try { codec.stop() } catch (_: Exception) {}
    codec.release()
    val ok = muxing && frames > 0
    try {
      if (muxing) muxer.stop()
    } catch (e: Exception) {
      Log.w(TAG, "muxer stop", e)
    }
    muxer.release()
    return ok
  }

  private fun drain(end: Boolean) {
    var waits = 0
    while (true) {
      val index = codec.dequeueOutputBuffer(info, if (end) 10_000 else 0)
      when {
        index == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!end || ++waits > 100) return
        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
          if (!muxing) {
            track = muxer.addTrack(codec.outputFormat)
            muxer.start()
            muxing = true
          }
        }
        index >= 0 -> {
          val out = codec.getOutputBuffer(index)
          if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
          if (out != null && info.size > 0 && muxing) {
            out.position(info.offset)
            out.limit(info.offset + info.size)
            muxer.writeSampleData(track, out, info)
          }
          codec.releaseOutputBuffer(index, false)
          if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
        }
      }
    }
  }
}
