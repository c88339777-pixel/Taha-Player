package ir.myplayer

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.FileInputStream
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer

private const val RATE = 16000
private const val FRAME = 512
private const val CONTEXT = 64

class SyncFailed(message: String) : Exception(message)

// Silero voice detection: an offline neural network that says how likely each 32 ms holds speech
internal class Voice(context: Context) : AutoCloseable {
  private val env = OrtEnvironment.getEnvironment()
  private val session: OrtSession = env.createSession(context.assets.open("silero_vad.onnx").use { it.readBytes() }, OrtSession.SessionOptions().apply { setIntraOpNumThreads(1) })

  // live use: feed 512 samples at a time, the model remembers what it heard before
  private var state = FloatArray(2 * 128)
  private val input = FloatArray(CONTEXT + FRAME)

  fun reset() { state = FloatArray(2 * 128); input.fill(0f) }

  fun next(samples: FloatArray, at: Int = 0): Float {
    System.arraycopy(input, FRAME, input, 0, CONTEXT)
    System.arraycopy(samples, at, input, CONTEXT, FRAME)
    var p = 0f
    OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, input.size.toLong())).use { x ->
      OnnxTensor.createTensor(env, FloatBuffer.wrap(state), longArrayOf(2, 1, 128)).use { s ->
        OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(RATE.toLong())), longArrayOf()).use { sr ->
          session.run(mapOf("input" to x, "state" to s, "sr" to sr)).use { r ->
            p = (r.get(0) as OnnxTensor).floatBuffer.get(0)
            val next = FloatArray(state.size)
            (r.get(1) as OnnxTensor).floatBuffer.get(next)
            state = next
          }
        }
      }
    }
    return p
  }

  fun probabilities(samples: FloatArray, stop: () -> Boolean): FloatArray {
    reset()
    val out = FloatArray(samples.size / FRAME)
    for (i in out.indices) {
      if (stop()) break
      out[i] = next(samples, i * FRAME)
    }
    return out
  }
  override fun close() { session.close() }
}

// decode `length` ms of the film's sound from `start`, mono at 16 kHz
private fun sound(context: Context, uri: Uri, track: Int, start: Long, length: Long, stop: () -> Boolean): FloatArray {
  val extractor = MediaExtractor()
  var codec: MediaCodec? = null
  try {
    extractor.setDataSource(context, uri, null)
    val format = extractor.getTrackFormat(track)
    extractor.selectTrack(track)
    extractor.seekTo(start * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
    codec = decoder
    decoder.configure(format, null, null, 0)
    decoder.start()
    val out = FloatArray((length * RATE / 1000).toInt())
    val counts = IntArray(out.size)
    var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
    var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
    var float = false
    val info = MediaCodec.BufferInfo()
    var fed = false
    var idle = 0
    while (!stop() && idle < 200) {
      if (!fed) {
        val i = decoder.dequeueInputBuffer(5000)
        if (i >= 0) {
          val n = extractor.readSampleData(decoder.getInputBuffer(i)!!, 0)
          if (n < 0 || extractor.sampleTime > (start + length) * 1000) { decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); fed = true }
          else { decoder.queueInputBuffer(i, 0, n, extractor.sampleTime, 0); extractor.advance() }
        }
      }
      val o = decoder.dequeueOutputBuffer(info, 5000)
      if (o >= 0) {
        idle = 0
        val data = decoder.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
        data.position(info.offset); data.limit(info.offset + info.size)
        val frames = info.size / ((if (float) 4 else 2) * channels)
        val first = (info.presentationTimeUs / 1000000.0 - start / 1000.0) * RATE
        for (f in 0 until frames) {
          var sum = 0f
          for (c in 0 until channels) sum += if (float) data.float else data.short / 32768f
          val at = (first + f.toDouble() * RATE / rate).toInt()
          if (at >= 0 && at < out.size) { out[at] += sum / channels; counts[at]++ }
        }
        decoder.releaseOutputBuffer(o, false)
        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
      } else if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
        val f = decoder.outputFormat
        rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        float = f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
      } else if (fed) idle++
    }
    // several input samples fall on one output sample: average them
    for (i in out.indices) if (counts[i] > 1) out[i] = out[i] / counts[i].toFloat()
    return out
  } finally {
    runCatching { codec?.stop() }
    codec?.release()
    extractor.release()
  }
}

private fun listen(context: Context, uri: Uri, cues: List<Cue>, say: (String) -> Unit, stop: () -> Boolean): Pair<List<Cue>, Fit> {
  val extractor = MediaExtractor()
  var track = -1
  var duration = 0L
  try {
    extractor.setDataSource(context, uri, null)
    for (i in 0 until extractor.trackCount) {
      val f = extractor.getTrackFormat(i)
      if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
        track = i
        if (f.containsKey(MediaFormat.KEY_DURATION)) duration = f.getLong(MediaFormat.KEY_DURATION) / 1000
        break
      }
    }
  } finally { extractor.release() }
  if (track < 0) throw SyncFailed(context.tr("صدای فیلم خوانده نشد", "Could not read the sound"))
  if (duration <= 0) duration = cues.last().end

  // a few short parts spread over the film are enough, and much faster than all of it
  val part = 90000L
  val starts = if (duration <= part * 6) listOf(0L) else (0 until 6).map { duration * (8 + it * 15) / 100 }
  val length = if (starts.size == 1) duration else part
  val windows = ArrayList<Window>()
  Voice(context).use { voice ->
    fun hear(start: Long, ms: Long): Window {
      val p = voice.probabilities(sound(context, uri, track, start, ms, stop), stop)
      if (stop()) throw SyncFailed("")
      val bins = FloatArray((ms / BIN).toInt())
      val count = IntArray(bins.size)
      for (i in p.indices) {
        val b = ((i * FRAME + FRAME / 2) * 1000L / RATE / BIN).toInt()
        if (b < bins.size) { bins[b] += p[i]; count[b]++ }
      }
      for (i in bins.indices) if (count[i] > 0) bins[i] /= count[i].toFloat()
      return Window(start, bins)
    }
    // first the quick way: a few parts and one shift for the whole film
    starts.forEachIndexed { n, start ->
      if (stop()) throw SyncFailed("")
      say(context.tr("گوش دادن به فیلم… ${n + 1} از ${starts.size}", "Listening… ${n + 1} of ${starts.size}"))
      windows.add(hear(start, length))
      // if two thirds of the film already give a clear answer, stop early
      if (n == 3) align(windows, cues)?.let { if (it.score > 0.3 && it.margin > 0.08 && it.scale == 1.0) return cues to it }
    }
    say(context.tr("تطبیق زیرنویس…", "Matching the subtitle…"))
    val fit = align(windows, cues)
    if (fit != null && fit.score >= 0.08 && fit.margin >= 0.015) return cues to fit

    // no single clear shift: hear the whole film and let the shift change between parts
    val piece = 300000L
    val all = ArrayList<Window>()
    var at = 0L
    while (at < duration - 30000) {
      say(context.tr("بررسی دقیق کل فیلم… ${at * 100 / duration}٪ (چند دقیقه طول می‌کشد)", "Checking the whole film… ${at * 100 / duration}% (takes a few minutes)"))
      all.add(hear(at, minOf(piece, duration - at)))
      at += piece
    }
    say(context.tr("تطبیق زیرنویس…", "Matching the subtitle…"))
    val found = alignPieces(all, cues)
    if (found != null && found.trust >= 0.12) {
      var changes = 1
      for (i in 1 until found.offsets.size) if (Math.abs(found.offsets[i] - found.offsets[i - 1]) > BIN) changes++
      return found.cues to Fit(found.offsets[0], found.scale, found.trust, 0.0, true, changes)
    }
    val percent = Math.round((found?.trust ?: 0.0) * 100).coerceAtLeast(0)
    throw SyncFailed(context.tr("کل فیلم بررسی شد ولی تطبیق مطمئنی پیدا نشد (امتیاز $percent). احتمالاً متن این زیرنویس برای این فیلم نیست.",
      "The whole film was checked but there is no confident match (score $percent). This subtitle is probably for something else."))
  }
}

// lines of the chosen file, or of the subtitle inside the video
private fun lines(context: Context, uri: Uri, external: String?, say: (String) -> Unit): List<Cue> {
  val cues = if (external != null) parseCues(external) else {
    say(context.tr("خواندن زیرنویس داخل فیلم…", "Reading the built-in subtitle…"))
    context.contentResolver.openFileDescriptor(uri, "r")!!.use { d ->
      FileInputStream(d.fileDescriptor).use { Mkv(it.channel).subtitles() }
    }
  }
  if (cues.size < 5) throw SyncFailed(context.tr("زیرنویس متنی (SRT) پیدا نشد", "No text (SRT) subtitle found"))
  return cues
}

// runs in the background with a cancellable dialog; done gets the original lines and the correction
fun Activity.autoSync(uri: Uri, external: String?, done: (List<Cue>, Fit) -> Unit) {
  val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
  val dialog = AlertDialog.Builder(this).setTitle(tr("هماهنگی هوشمند زیرنویس", "Smart subtitle sync")).setMessage("…")
    .setNegativeButton(android.R.string.cancel) { _, _ -> cancelled.set(true) }.setCancelable(false).show()
  val say: (String) -> Unit = { m -> runOnUiThread { if (!isDestroyed) dialog.setMessage(m) } }
  Thread {
    val result = runCatching {
      val cues = lines(this, uri, external, say)
      listen(this, uri, cues, say) { cancelled.get() || isDestroyed }
    }
    runOnUiThread {
      if (cancelled.get() || isDestroyed) return@runOnUiThread
      dialog.dismiss()
      result.onSuccess { (cues, fit) ->
        done(cues, fit)
        val seconds = fit.offsetMs / 1000.0
        AlertDialog.Builder(this).setTitle(tr("هماهنگ شد", "Synchronized"))
          .setMessage((if (fit.pieces > 1) tr("زیرنویس در ${fit.pieces} بخش جداگانه هماهنگ شد", "Synchronized in ${fit.pieces} separate parts")
            else tr("جابه‌جایی: $seconds ثانیه", "Shift: $seconds s")) + if (fit.scale != 1.0) "\n" + tr("سرعت زیرنویس هم اصلاح شد", "Speed corrected too") else "")
          .setPositiveButton("OK", null).show()
      }.onFailure {
        AlertDialog.Builder(this).setTitle(tr("هماهنگ نشد", "Not synchronized")).setMessage(it.message ?: it.javaClass.simpleName).setPositiveButton("OK", null).show()
      }
    }
  }.start()
}
