package ir.myplayer

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.nio.FloatBuffer
import java.nio.LongBuffer

private const val RATE = 16000
private const val FRAME = 512
private const val CONTEXT = 64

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

  override fun close() { session.close() }
}
