package com.ftpflix.blur

import android.opengl.GLES20
import com.ftpflix.BuildConfig

internal const val BLUR_VERTEX_SHADER = """
attribute vec2 a_Position;
attribute vec2 a_TexCoord;
uniform mat4 u_TexMatrix;
varying vec2 v_Uv;
void main() {
    gl_Position = vec4(a_Position, 0.0, 1.0);
    v_Uv = (u_TexMatrix * vec4(a_TexCoord, 0.0, 1.0)).xy;
}
"""

internal const val DOWN_FRAGMENT_SHADER = """
precision mediump float;
varying vec2 v_Uv;
uniform sampler2D u_Tex;
uniform vec2 u_HalfPixel;
uniform float u_Offset;
void main() {
    vec2 o = u_HalfPixel * u_Offset;
    vec4 sum = texture2D(u_Tex, v_Uv) * 4.0;
    sum += texture2D(u_Tex, v_Uv - o);
    sum += texture2D(u_Tex, v_Uv + o);
    sum += texture2D(u_Tex, v_Uv + vec2(o.x, -o.y));
    sum += texture2D(u_Tex, v_Uv - vec2(o.x, -o.y));
    gl_FragColor = sum / 8.0;
}
"""

internal const val DOWN_FRAGMENT_SHADER_OES = """
#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 v_Uv;
uniform samplerExternalOES u_Tex;
uniform vec2 u_HalfPixel;
uniform float u_Offset;
void main() {
    vec2 o = u_HalfPixel * u_Offset;
    vec4 sum = texture2D(u_Tex, v_Uv) * 4.0;
    sum += texture2D(u_Tex, v_Uv - o);
    sum += texture2D(u_Tex, v_Uv + o);
    sum += texture2D(u_Tex, v_Uv + vec2(o.x, -o.y));
    sum += texture2D(u_Tex, v_Uv - vec2(o.x, -o.y));
    gl_FragColor = sum / 8.0;
}
"""

internal const val UP_FRAGMENT_SHADER = """
precision mediump float;
varying vec2 v_Uv;
uniform sampler2D u_Tex;
uniform vec2 u_HalfPixel;
uniform float u_Offset;
void main() {
    vec2 o = u_HalfPixel * u_Offset;
    vec4 sum = texture2D(u_Tex, v_Uv + vec2(-o.x * 2.0, 0.0));
    sum += texture2D(u_Tex, v_Uv + vec2(-o.x,  o.y)) * 2.0;
    sum += texture2D(u_Tex, v_Uv + vec2(0.0,  o.y * 2.0));
    sum += texture2D(u_Tex, v_Uv + vec2( o.x,  o.y)) * 2.0;
    sum += texture2D(u_Tex, v_Uv + vec2( o.x * 2.0, 0.0));
    sum += texture2D(u_Tex, v_Uv + vec2( o.x, -o.y)) * 2.0;
    sum += texture2D(u_Tex, v_Uv + vec2(0.0, -o.y * 2.0));
    sum += texture2D(u_Tex, v_Uv + vec2(-o.x, -o.y)) * 2.0;
    gl_FragColor = sum / 12.0;
}
"""

internal const val COMPOSITE_FRAGMENT_SHADER = """
precision mediump float;
varying vec2 v_Uv;
uniform sampler2D u_Tex;
uniform vec4 u_Tint;
uniform float u_Saturation;
uniform float u_Brightness;
uniform float u_NoiseAmount;
uniform float u_Seed;
float hash(vec2 p) {
    return fract(sin(dot(p, vec2(12.9898, 78.233)) + u_Seed) * 43758.5453);
}
void main() {
    vec3 c = texture2D(u_Tex, v_Uv).rgb;
    float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
    c = mix(vec3(l), c, u_Saturation);
    c *= u_Brightness;
    c = mix(c, u_Tint.rgb, u_Tint.a);
    c += (hash(gl_FragCoord.xy) - 0.5) * u_NoiseAmount;
    gl_FragColor = vec4(c, 1.0);
}
"""

internal class Program private constructor(val id: Int) {
    val aPosition = GLES20.glGetAttribLocation(id, "a_Position")
    val aTexCoord = GLES20.glGetAttribLocation(id, "a_TexCoord")
    val uTex = GLES20.glGetUniformLocation(id, "u_Tex")
    val uHalfPixel = GLES20.glGetUniformLocation(id, "u_HalfPixel")
    val uOffset = GLES20.glGetUniformLocation(id, "u_Offset")
    val uTexMatrix = GLES20.glGetUniformLocation(id, "u_TexMatrix")
    val uTint = GLES20.glGetUniformLocation(id, "u_Tint")
    val uSaturation = GLES20.glGetUniformLocation(id, "u_Saturation")
    val uBrightness = GLES20.glGetUniformLocation(id, "u_Brightness")
    val uNoiseAmount = GLES20.glGetUniformLocation(id, "u_NoiseAmount")
    val uSeed = GLES20.glGetUniformLocation(id, "u_Seed")

    companion object {
        fun create(vertexSrc: String, fragmentSrc: String): Program {
            val vertex = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
            val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
            return Program(linkProgram(vertex, fragment))
        }
    }
}

@Suppress("DEPRECATION")
internal fun compileShader(type: Int, source: String): Int {
    val shader = GLES20.glCreateShader(type)
    GLES20.glShaderSource(shader, source)
    GLES20.glCompileShader(shader)
    val status = IntArray(1)
    GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
    if (status[0] == 0) {
        val log = GLES20.glGetShaderInfoLog(shader)
        GLES20.glDeleteShader(shader)
        throw IllegalStateException("Shader compile failed: $log")
    }
    return shader
}

@Suppress("DEPRECATION")
internal fun linkProgram(vertex: Int, fragment: Int): Int {
    val program = GLES20.glCreateProgram()
    GLES20.glAttachShader(program, vertex)
    GLES20.glAttachShader(program, fragment)
    GLES20.glLinkProgram(program)
    val status = IntArray(1)
    GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
    GLES20.glDeleteShader(vertex)
    GLES20.glDeleteShader(fragment)
    if (status[0] == 0) {
        val log = GLES20.glGetProgramInfoLog(program)
        GLES20.glDeleteProgram(program)
        throw IllegalStateException("Program link failed: $log")
    }
    return program
}

internal fun checkGlError(op: String) {
    if (!BuildConfig.DEBUG) return
    val error = GLES20.glGetError()
    if (error != GLES20.GL_NO_ERROR) {
        throw IllegalStateException("$op: GL error 0x${Integer.toHexString(error)}")
    }
}
