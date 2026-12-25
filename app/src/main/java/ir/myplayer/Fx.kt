package ir.myplayer

import android.content.Context
import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect

private const val VERTEX = """
attribute vec4 aPos;
varying vec2 uv;
void main() { gl_Position = aPos; uv = aPos.xy * 0.5 + 0.5; }
"""

private const val FRAGMENT = """
precision mediump float;
uniform sampler2D tex;
uniform vec2 px;
uniform float sharp, sat, scale, shift;
varying vec2 uv;
void main() {
  vec3 c = texture2D(tex, uv).rgb;
  if (sharp > 0.001) {
    vec3 n = texture2D(tex, uv + vec2(px.x, 0.0)).rgb + texture2D(tex, uv - vec2(px.x, 0.0)).rgb
           + texture2D(tex, uv + vec2(0.0, px.y)).rgb + texture2D(tex, uv - vec2(0.0, px.y)).rgb;
    c = clamp(c + sharp * (4.0 * c - n), 0.0, 1.0);
  }
  float y = dot(c, vec3(0.213, 0.715, 0.072));
  c = mix(vec3(y), c, sat);
  gl_FragColor = vec4(clamp(c * scale + shift, 0.0, 1.0), 1.0);
}
"""

// one GPU pass; the values are read on every frame, so sliders work live
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object Fx : GlEffect {
  @Volatile var on = false
  @Volatile var bright = 1f
  @Volatile var contrast = 1f
  @Volatile var sat = 1f
  @Volatile var sharp = 0f

  override fun toGlShaderProgram(context: Context, useHdr: Boolean) = object : BaseGlShaderProgram(useHdr, 1) {
    private val program = GlProgram(VERTEX, FRAGMENT).apply {
      setBufferAttribute("aPos", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
    }
    private var size = Size(1, 1)

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
      size = Size(inputWidth, inputHeight)
      return size
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
      try {
        program.use()
        program.setSamplerTexIdUniform("tex", inputTexId, 0)
        program.setFloatsUniform("px", floatArrayOf(1f / size.width, 1f / size.height))
        program.setFloatUniform("sharp", if (on) sharp else 0f)
        program.setFloatUniform("sat", if (on) sat else 1f)
        program.setFloatUniform("scale", if (on) contrast * bright else 1f)
        program.setFloatUniform("shift", if (on) 0.5f * (1 - contrast) else 0f)
        program.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GlUtil.checkGlError()
      } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e, presentationTimeUs)
      }
    }

    override fun release() {
      super.release()
      runCatching { program.delete() }
    }
  }
}
