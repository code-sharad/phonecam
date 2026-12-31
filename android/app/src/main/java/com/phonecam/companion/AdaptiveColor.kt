package com.phonecam.companion

import android.opengl.GLES11Ext
import android.opengl.GLES20 as GL
import java.nio.FloatBuffer

/** GL-thread only. Alternate two tiny textures so analysis never reads its own output. */
internal class AdaptiveColor {
    private val textures = IntArray(2)
    private val framebuffer = IntArray(1)
    private var current = 0
    private var lastNs = 0L
    private var lastTorch = false
    private var program = 0
    private var position = -1
    private var history = -1
    private var face = -1
    private var speed = -1
    private var torch = -1

    fun initialize(link: (String, String) -> Int) {
        program = link(VERTEX, ANALYSIS)
        position = GL.glGetAttribLocation(program, "aPosition")
        history = GL.glGetUniformLocation(program, "uHistory")
        face = GL.glGetUniformLocation(program, "uRegion")
        speed = GL.glGetUniformLocation(program, "uSpeed")
        torch = GL.glGetUniformLocation(program, "uTorch")
        GL.glGenTextures(2, textures, 0)
        GL.glGenFramebuffers(1, framebuffer, 0)
        try {
            GL.glBindFramebuffer(GL.GL_FRAMEBUFFER, framebuffer[0])
            for (texture in textures) {
                GL.glBindTexture(GL.GL_TEXTURE_2D, texture)
                GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, GL.GL_NEAREST)
                GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, GL.GL_NEAREST)
                GL.glTexImage2D(GL.GL_TEXTURE_2D, 0, GL.GL_RGBA, 2, 1, 0, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, null)
                attach(texture)
                check(GL.glCheckFramebufferStatus(GL.GL_FRAMEBUFFER) == GL.GL_FRAMEBUFFER_COMPLETE)
                GL.glClearColor(0.5f, 0.5f, 0.5f, 0f)
                GL.glClear(GL.GL_COLOR_BUFFER_BIT)
            }
        } finally {
            GL.glBindFramebuffer(GL.GL_FRAMEBUFFER, 0)
            GL.glBindTexture(GL.GL_TEXTURE_2D, 0)
            GL.glClearColor(0f, 0f, 0f, 1f)
        }
    }

    private fun attach(texture: Int) {
        GL.glFramebufferTexture2D(GL.GL_FRAMEBUFFER, GL.GL_COLOR_ATTACHMENT0, GL.GL_TEXTURE_2D, texture, 0)
    }

    fun bind(sampler: Int) {
        GL.glActiveTexture(GL.GL_TEXTURE1)
        GL.glBindTexture(GL.GL_TEXTURE_2D, textures[current])
        GL.glUniform1i(sampler, 1)
        GL.glActiveTexture(GL.GL_TEXTURE0)
    }

    fun update(ns: Long, source: Int, quad: FloatBuffer, region: FaceLight.Target?, torchOn: Boolean, locked: Boolean) {
        val blend = blendFactor(ns, lastNs, torchOn != lastTorch, locked)
        if (blend == 0f) return
        GL.glBindFramebuffer(GL.GL_FRAMEBUFFER, framebuffer[0])
        attach(textures[1 - current])
        GL.glViewport(0, 0, 2, 1)
        GL.glUseProgram(program)
        bind(history)
        GL.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, source)
        if (region == null) GL.glUniform4f(face, 0f, 0f, 0f, 0f)
        else GL.glUniform4f(face, region.x, region.y, region.width, region.height)
        GL.glUniform1f(speed, blend)
        GL.glUniform1f(torch, if (torchOn) 1f else 0f)
        quad.position(0)
        GL.glEnableVertexAttribArray(position)
        GL.glVertexAttribPointer(position, 2, GL.GL_FLOAT, false, 0, quad)
        GL.glDrawArrays(GL.GL_TRIANGLE_STRIP, 0, 4)
        GL.glDisableVertexAttribArray(position)
        GL.glBindFramebuffer(GL.GL_FRAMEBUFFER, 0)
        current = 1 - current
        lastNs = ns
        lastTorch = torchOn
    }

    fun release() {
        GL.glDeleteFramebuffers(1, framebuffer, 0)
        GL.glDeleteTextures(2, textures, 0)
        if (program != 0) GL.glDeleteProgram(program)
    }

    companion object {
        fun blendFactor(ns: Long, last: Long, torchChanged: Boolean, locked: Boolean): Float = when {
            last == 0L -> 1f
            locked -> 0f
            ns - last > 1_000_000_000L -> 1f
            torchChanged -> 0.5f
            ns - last < 150_000_000L -> 0f
            else -> 0.25f
        }

        const val VERTEX = """
            attribute vec4 aPosition;
            void main() { gl_Position = aPosition; }
        """

        // Left texel encodes scene gains. Right encodes local gains and shadow fill.
        // Gain range 0.75..1.25, identity at 0.5. Always sample the original camera.
        const val ANALYSIS = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTexture;
            uniform sampler2D uHistory;
            uniform vec4 uRegion;
            uniform float uSpeed;
            uniform float uTorch;
            const vec3 lum = vec3(0.2126, 0.7152, 0.0722);
            void main() {
                bool local = gl_FragCoord.x > 1.0;
                vec3 total = vec3(0.0);
                float count = 0.0;
                for (int j = 0; j < 6; j++) {
                    for (int i = 0; i < 8; i++) {
                        vec2 uv = (vec2(float(i), float(j)) + 0.5) / vec2(8.0, 6.0);
                        if (local) uv = uRegion.xy + (uv - 0.5) * uRegion.zw * 0.68;
                        vec3 c = texture2D(sTexture, uv).rgb;
                        float y = dot(c, lum);
                        float hi = max(c.r, max(c.g, c.b));
                        float lo = min(c.r, min(c.g, c.b));
                        float valid = smoothstep(0.06, 0.19, y) * (1.0 - smoothstep(0.88, 0.99, hi));
                        if (local) {
                            if (uRegion.z <= 0.0) valid = 0.0;
                        } else {
                            valid *= smoothstep(0.20, 0.50, y) * (1.0 - smoothstep(0.10, 0.34, (hi - lo) / max(hi, 0.01)));
                            vec2 d = abs(uv - uRegion.xy);
                            if (d.x < uRegion.z * 0.6 && d.y < uRegion.w * 0.6) valid = 0.0;
                        }
                        total += c * valid;
                        count += valid;
                    }
                }
                vec3 mean = total / max(count, 0.01);
                float l = dot(mean, lum);
                float confidence = smoothstep(2.0, 10.0, count);
                vec3 gain;
                float fill = 0.0;
                if (local) {
                    // Correct only excess magenta or yellow. Never force skin to a fixed color.
                    float pink = max(0.0, min(mean.r, mean.b) - mean.g - 0.012);
                    pink += 0.065 * smoothstep(0.06, 0.21, mean.r - mean.g)
                            * (1.0 - smoothstep(0.0, 0.06, mean.g - mean.b));
                    float yellow = max(0.0, mean.g - mean.b - 0.080);
                    gain = vec3(-0.65, 0.95, -0.60) * pink +
                           vec3(-0.42, -0.18, 1.15) * yellow;
                    fill = (1.0 - smoothstep(0.24, 0.61, l)) * mix(1.0, 0.55, uTorch);
                } else {
                    gain = vec3(l) / max(mean, vec3(0.05)) - 1.0;
                    gain *= 0.80;
                }
                gain = clamp(gain, vec3(-0.15), vec3(0.18)) * confidence;
                vec4 next = vec4(0.5 + gain * 2.0, fill * confidence);
                vec4 old = texture2D(uHistory, vec2(gl_FragCoord.x * 0.5, 0.5));
                gl_FragColor = mix(old, next, uSpeed);
            }
        """
    }
}
