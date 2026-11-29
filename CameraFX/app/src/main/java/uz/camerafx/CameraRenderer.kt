package uz.camerafx

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.opengles.GL10
import kotlin.math.exp
import kotlin.math.max

/** Video yozish uchun EGL_RECORDABLE_ANDROID bayrog'i bor config tanlaydi */
class RecordableConfigChooser : GLSurfaceView.EGLConfigChooser {
    override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
        val withRec = intArrayOf(0x3024, 8, 0x3023, 8, 0x3022, 8, 0x3021, 8, 0x3040, 4, 0x3142, 1, 0x3038)
        val without = intArrayOf(0x3024, 8, 0x3023, 8, 0x3022, 8, 0x3021, 8, 0x3040, 4, 0x3038)
        val cfg = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (!egl.eglChooseConfig(display, withRec, cfg, 1, num) || num[0] == 0) {
            egl.eglChooseConfig(display, without, cfg, 1, num)
        }
        return cfg[0] ?: throw IllegalArgumentException("EGLConfig topilmadi")
    }
}

/**
 * 1-o'tish: kamera (OES) -> FBO (to'g'ri yo'nalish, markazdan kesish, ko'zgu)
 * 2-o'tish: FBO -> ekran (effektlar bitta shaderda) va, agar yozilayotgan bo'lsa, encoder surface'ga ham.
 */
class CameraRenderer(private val onReady: () -> Unit) : GLSurfaceView.Renderer {

    companion object {
        val FX_NAMES = listOf(
            "Rang", "Yaltiroq", "RGB", "Vinyeta", "Don", "VHS",
            "Nur", "Uchqun", "Qor", "To'lqin", "Neon"
        )
        val FX_COUNT = FX_NAMES.size

        private val CAM_VS = """
            attribute vec4 aPos;
            attribute vec2 aTex;
            uniform mat4 uMvp;
            uniform mat4 uTexMat;
            varying vec2 vTex;
            void main() {
                gl_Position = uMvp * aPos;
                vTex = (uTexMat * vec4(aTex, 0.0, 1.0)).xy;
            }
        """.trimIndent()

        private val CAM_FS = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES uCam;
            void main() {
                gl_FragColor = texture2D(uCam, vTex);
            }
        """.trimIndent()

        private val FX_VS = """
            attribute vec4 aPos;
            varying vec2 vUv;
            void main() {
                gl_Position = aPos;
                vUv = aPos.xy * 0.5 + 0.5;
            }
        """.trimIndent()

        private val FX_FS = """
            precision highp float;
            varying vec2 vUv;
            uniform sampler2D uTex;
            uniform float uTime;
            uniform float uStr;
            uniform vec2 uRes;
            uniform vec4 uGrade;
            uniform float uFx[$FX_COUNT];

            float hash(vec2 p) {
                return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453);
            }
            float lum(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }

            vec3 sparkles(vec2 uv, float t) {
                vec3 acc = vec3(0.0);
                float asp = uRes.x / uRes.y;
                for (int i = 0; i < 3; i++) {
                    float fi = float(i);
                    float sc = 7.0 + fi * 6.0;
                    vec2 p = vec2(uv.x * asp, uv.y) * sc;
                    p.y -= t * (0.25 + 0.15 * fi);
                    vec2 id = floor(p);
                    vec2 f = fract(p) - 0.5;
                    float h = hash(id + fi * 13.7);
                    vec2 off = (vec2(hash(id + 3.1), hash(id + 7.7)) - 0.5) * 0.6;
                    float d = length(f - off);
                    float r = 0.05 + 0.07 * h;
                    float tw = 0.5 + 0.5 * sin(t * 3.0 + h * 40.0);
                    float live = step(0.75, h);
                    float m = (1.0 - smoothstep(r * 0.15, r, d)) * live * tw;
                    float glow = (1.0 - smoothstep(0.0, r * 3.0, d)) * live * 0.25 * tw;
                    vec3 c = 0.55 + 0.45 * cos(6.2831 * (h * 3.0 + vec3(0.0, 0.33, 0.67)));
                    acc += c * (m + glow);
                }
                return acc;
            }

            float snow(vec2 uv, float t) {
                float acc = 0.0;
                float asp = uRes.x / uRes.y;
                for (int i = 0; i < 3; i++) {
                    float fi = float(i);
                    float sc = 10.0 + fi * 8.0;
                    vec2 p = vec2(uv.x * asp, uv.y) * sc;
                    p.y += t * (0.6 + 0.4 * fi);
                    p.x += sin(t * 0.7 + p.y * 0.5 + fi) * 0.4;
                    vec2 id = floor(p);
                    vec2 f = fract(p) - 0.5;
                    float h = hash(id + fi * 5.3);
                    vec2 off = (vec2(hash(id + 1.7), hash(id + 9.1)) - 0.5) * 0.6;
                    float d = length(f - off);
                    float r = 0.04 + 0.05 * h;
                    acc += (1.0 - smoothstep(r * 0.3, r, d)) * step(0.7, h);
                }
                return acc;
            }

            void main() {
                float s = uStr;
                float fRang = uFx[0] * s;
                float fGlow = uFx[1] * s;
                float fRgb = uFx[2] * s;
                float fVig = uFx[3] * s;
                float fGrain = uFx[4] * s;
                float fVhs = uFx[5] * s;
                float fLeak = uFx[6] * s;
                float fSpark = uFx[7] * s;
                float fSnow = uFx[8] * s;
                float fWave = uFx[9] * s;
                float fNeon = uFx[10] * s;

                vec2 uv = vUv;
                vec2 px = 1.0 / uRes;

                if (fWave > 0.01) {
                    uv.x += sin(uv.y * 20.0 + uTime * 2.0) * 0.004 * fWave;
                    uv.y += cos(uv.x * 16.0 + uTime * 1.6) * 0.004 * fWave;
                }
                if (fVhs > 0.01) {
                    float line = floor(uv.y * 220.0);
                    float jit = hash(vec2(line, floor(uTime * 10.0))) - 0.5;
                    float band = step(0.985, hash(vec2(floor(uv.y * 25.0), floor(uTime * 4.0))));
                    uv.x += (jit * 0.002 + band * 0.012) * fVhs;
                }
                uv = clamp(uv, 0.001, 0.999);

                vec3 col;
                if (fRgb > 0.01) {
                    float ca = 0.007 * fRgb;
                    vec2 dir = uv - 0.5;
                    col.r = texture2D(uTex, uv + dir * ca).r;
                    col.g = texture2D(uTex, uv).g;
                    col.b = texture2D(uTex, uv - dir * ca).b;
                } else {
                    col = texture2D(uTex, uv).rgb;
                }

                if (fNeon > 0.01) {
                    float lx = lum(texture2D(uTex, uv + vec2(px.x * 1.5, 0.0)).rgb)
                             - lum(texture2D(uTex, uv - vec2(px.x * 1.5, 0.0)).rgb);
                    float ly = lum(texture2D(uTex, uv + vec2(0.0, px.y * 1.5)).rgb)
                             - lum(texture2D(uTex, uv - vec2(0.0, px.y * 1.5)).rgb);
                    float e = length(vec2(lx, ly));
                    vec3 neon = 0.5 + 0.5 * cos(6.2831 * (uTime * 0.08 + uv.y * 0.5 + vec3(0.0, 0.33, 0.67)));
                    col += neon * smoothstep(0.06, 0.35, e) * 1.4 * fNeon;
                }

                if (fGlow > 0.01) {
                    vec3 b = vec3(0.0);
                    for (int i = 0; i < 8; i++) {
                        float a = float(i) * 0.785398;
                        vec2 o = vec2(cos(a), sin(a));
                        b += texture2D(uTex, clamp(uv + o * px * 6.0, 0.0, 1.0)).rgb;
                        b += texture2D(uTex, clamp(uv + o * px * 16.0, 0.0, 1.0)).rgb;
                    }
                    b /= 16.0;
                    col += max(b - 0.4, 0.0) * 1.8 * fGlow;
                    col += b * 0.18 * fGlow;
                }

                if (fRang > 0.01) {
                    float l = lum(col);
                    col = mix(vec3(l), col, 1.0 + 0.35 * fRang);
                    col = (col - 0.5) * (1.0 + 0.15 * fRang) + 0.5;
                    col += mix(vec3(-0.02, 0.02, 0.05), vec3(0.06, 0.03, -0.03),
                               smoothstep(0.2, 0.8, l)) * fRang;
                }

                // Sahnaga mos rang sozlamasi (ekspozitsiya, kontrast, to'yinganlik, iliqlik)
                col *= 1.0 + uGrade.x;
                col = (col - 0.5) * (1.0 + uGrade.y) + 0.5;
                float lg = lum(col);
                col = mix(vec3(lg), col, 1.0 + uGrade.z);
                col += vec3(0.10, 0.02, -0.10) * uGrade.w;

                if (fLeak > 0.01) {
                    float asp = uRes.x / uRes.y;
                    vec2 c = vec2(1.05 + 0.1 * sin(uTime * 0.4),
                                  0.25 + 0.5 * (0.5 + 0.5 * sin(uTime * 0.23)));
                    float g = 1.0 - smoothstep(0.0, 0.8, distance(uv * vec2(asp, 1.0), c * vec2(asp, 1.0)));
                    vec3 lc = mix(vec3(1.0, 0.3, 0.1), vec3(1.0, 0.8, 0.3), uv.y);
                    col += lc * g * 0.4 * fLeak;
                    float g2 = 1.0 - smoothstep(0.0, 0.7, distance(uv * vec2(asp, 1.0),
                                          vec2(-0.05, 0.9 - 0.3 * sin(uTime * 0.31)) * vec2(asp, 1.0)));
                    col += vec3(0.5, 0.2, 0.9) * g2 * 0.25 * fLeak;
                }

                if (fSpark > 0.01) {
                    col += sparkles(uv, uTime) * fSpark;
                }
                if (fSnow > 0.01) {
                    col += vec3(snow(uv, uTime)) * 0.9 * fSnow;
                }

                if (fVhs > 0.01) {
                    col *= 1.0 - 0.10 * fVhs * (0.5 + 0.5 * sin(uv.y * uRes.y * 1.5));
                    col += vec3(0.02, 0.0, 0.03) * fVhs;
                }

                if (fVig > 0.01) {
                    float d = distance(uv, vec2(0.5));
                    float v = 1.0 - smoothstep(0.35, 0.95, d);
                    col *= mix(1.0, v, 0.75 * fVig);
                }

                if (fGrain > 0.01) {
                    float n = hash(uv * uRes + fract(uTime) * 100.0) - 0.5;
                    col += n * 0.14 * fGrain;
                }

                gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
            }
        """.trimIndent()
    }

    // --- tashqaridan boshqariladigan holat ---
    @Volatile var surfaceTexture: SurfaceTexture? = null
        private set
    @Volatile var bufW = 1920
    @Volatile var bufH = 1080
    @Volatile var rotationDeg = 90
    @Volatile var mirror = false
    @Volatile var strength = 1f
    @Volatile var captureCallback: ((Bitmap) -> Unit)? = null
    @Volatile var recorder: VideoRecorder? = null
    @Volatile var recordError: ((String) -> Unit)? = null

    /** Maqsad qiymatlar (UI/avto tahlil yozadi), GL oqimi ularga silliq yaqinlashadi */
    val fxTarget = FloatArray(FX_COUNT)
    val gradeTarget = FloatArray(4)
    private val fxCur = FloatArray(FX_COUNT)
    private val gradeCur = FloatArray(4)
    private var lastFrameNs = 0L

    // --- GL ---
    private val frameAvailable = AtomicBoolean(false)
    private var hasFrame = false
    private var viewW = 0
    private var viewH = 0
    private var camTex = 0
    private var fbo = 0
    private var fboTex = 0

    private var camProg = 0
    private var camPos = 0
    private var camTexCoord = 0
    private var camMvp = 0
    private var camTexMatLoc = 0
    private var camSampler = 0

    private var fxProg = 0
    private var fxPos = 0
    private var fxTexLoc = 0
    private var fxTimeLoc = 0
    private var fxStrLoc = 0
    private var fxResLoc = 0
    private var fxGradeLoc = 0
    private var fxOnLoc = 0

    // --- yozish (faqat GL oqimi) ---
    private var activeRec: VideoRecorder? = null
    private var encSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var lastEncNs = 0L

    private val mvp = FloatArray(16)
    private val texMat = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val t0 = System.nanoTime()

    private val posBuf = floatBuf(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val texBuf = floatBuf(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))

    fun viewWidth() = viewW
    fun viewHeight() = viewH

    private fun floatBuf(a: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(a)
            position(0)
        }

    private fun loadShader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(s)
            GLES20.glDeleteShader(s)
            throw RuntimeException("Shader xatosi: $log")
        }
        return s
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, loadShader(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, loadShader(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(p)
            throw RuntimeException("Link xatosi: $log")
        }
        return p
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)

        camProg = buildProgram(CAM_VS, CAM_FS)
        camPos = GLES20.glGetAttribLocation(camProg, "aPos")
        camTexCoord = GLES20.glGetAttribLocation(camProg, "aTex")
        camMvp = GLES20.glGetUniformLocation(camProg, "uMvp")
        camTexMatLoc = GLES20.glGetUniformLocation(camProg, "uTexMat")
        camSampler = GLES20.glGetUniformLocation(camProg, "uCam")

        fxProg = buildProgram(FX_VS, FX_FS)
        fxPos = GLES20.glGetAttribLocation(fxProg, "aPos")
        fxTexLoc = GLES20.glGetUniformLocation(fxProg, "uTex")
        fxTimeLoc = GLES20.glGetUniformLocation(fxProg, "uTime")
        fxStrLoc = GLES20.glGetUniformLocation(fxProg, "uStr")
        fxResLoc = GLES20.glGetUniformLocation(fxProg, "uRes")
        fxGradeLoc = GLES20.glGetUniformLocation(fxProg, "uGrade")
        fxOnLoc = GLES20.glGetUniformLocation(fxProg, "uFx[0]")

        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        camTex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        hasFrame = false
        frameAvailable.set(false)
        fbo = 0
        fboTex = 0
        encSurface = EGL14.EGL_NO_SURFACE
        activeRec = null
        lastFrameNs = 0L

        val st = SurfaceTexture(camTex)
        st.setOnFrameAvailableListener { frameAvailable.set(true) }
        surfaceTexture = st

        onReady()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewW = width
        viewH = height
        GLES20.glViewport(0, 0, width, height)

        if (fbo != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            GLES20.glDeleteTextures(1, intArrayOf(fboTex), 0)
        }
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        fboTex = t[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val f = IntArray(1)
        GLES20.glGenFramebuffers(1, f, 0)
        fbo = f[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTex, 0
        )
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun updateMvp() {
        val rot = ((rotationDeg % 360) + 360) % 360
        val sideways = rot == 90 || rot == 270
        val w = if (sideways) bufH.toFloat() else bufW.toFloat()
        val h = if (sideways) bufW.toFloat() else bufH.toFloat()
        val s = max(viewW / w, viewH / h)
        Matrix.setIdentityM(mvp, 0)
        if (mirror) Matrix.scaleM(mvp, 0, -1f, 1f, 1f)
        Matrix.scaleM(mvp, 0, s / (viewW / 2f), s / (viewH / 2f), 1f)
        Matrix.rotateM(mvp, 0, -rot.toFloat(), 0f, 0f, 1f)
        Matrix.scaleM(mvp, 0, bufW / 2f, bufH / 2f, 1f)
    }

    private fun smoothTargets() {
        val now = System.nanoTime()
        val dt = if (lastFrameNs == 0L) 0.016f else ((now - lastFrameNs) / 1e9f).coerceIn(0.001f, 0.1f)
        lastFrameNs = now
        val k = 1f - exp(-dt * 4f)
        for (i in 0 until FX_COUNT) fxCur[i] += (fxTarget[i] - fxCur[i]) * k
        for (i in 0 until 4) gradeCur[i] += (gradeTarget[i] - gradeCur[i]) * k
    }

    override fun onDrawFrame(gl: GL10?) {
        val st = surfaceTexture ?: return
        if (viewW == 0 || viewH == 0 || fbo == 0) return

        smoothTargets()

        if (frameAvailable.getAndSet(false)) {
            try {
                st.updateTexImage()
                st.getTransformMatrix(texMat)
                hasFrame = true
            } catch (e: Exception) {
            }
        }

        // 1-o'tish: kamera -> FBO
        if (hasFrame) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
            GLES20.glViewport(0, 0, viewW, viewH)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            updateMvp()

            GLES20.glUseProgram(camProg)
            GLES20.glUniformMatrix4fv(camMvp, 1, false, mvp, 0)
            GLES20.glUniformMatrix4fv(camTexMatLoc, 1, false, texMat, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
            GLES20.glUniform1i(camSampler, 0)
            GLES20.glEnableVertexAttribArray(camPos)
            GLES20.glVertexAttribPointer(camPos, 2, GLES20.GL_FLOAT, false, 0, posBuf)
            GLES20.glEnableVertexAttribArray(camTexCoord)
            GLES20.glVertexAttribPointer(camTexCoord, 2, GLES20.GL_FLOAT, false, 0, texBuf)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(camPos)
            GLES20.glDisableVertexAttribArray(camTexCoord)
        }

        // 2-o'tish: effektlar -> ekran
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, viewW, viewH)
        drawFxPass(viewW, viewH)

        // Suratga olish (effektlar bilan)
        val cb = captureCallback
        if (cb != null) {
            captureCallback = null
            cb(readScreen())
        }

        handleRecording()
    }

    private fun drawFxPass(w: Int, h: Int) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(fxProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex)
        GLES20.glUniform1i(fxTexLoc, 0)
        GLES20.glUniform1f(fxTimeLoc, (System.nanoTime() - t0) / 1_000_000_000f)
        GLES20.glUniform1f(fxStrLoc, strength)
        GLES20.glUniform2f(fxResLoc, w.toFloat(), h.toFloat())
        GLES20.glUniform4f(fxGradeLoc, gradeCur[0], gradeCur[1], gradeCur[2], gradeCur[3])
        GLES20.glUniform1fv(fxOnLoc, FX_COUNT, fxCur, 0)
        GLES20.glEnableVertexAttribArray(fxPos)
        GLES20.glVertexAttribPointer(fxPos, 2, GLES20.GL_FLOAT, false, 0, posBuf)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(fxPos)
    }

    // ---------- Video yozish (encoder surface'ga ikkinchi chizish) ----------
    private fun handleRecording() {
        val want = recorder
        var act = activeRec

        if (act != null && act !== want) {
            releaseEncSurface()
            act.glReleased()
            activeRec = null
            act = null
        }
        if (act == null && want != null && !want.stopping) {
            try {
                createEncSurface(want)
                activeRec = want
                act = want
                lastEncNs = 0L
            } catch (e: Exception) {
                recorder = null
                want.abort()
                recordError?.invoke(e.message ?: "encoder xatosi")
                return
            }
        }
        val rec = act ?: return

        val now = System.nanoTime()
        if (lastEncNs != 0L && now - lastEncNs < 30_000_000L) return // ~30 kadr/s
        lastEncNs = now

        val display = EGL14.eglGetCurrentDisplay()
        val ctx = EGL14.eglGetCurrentContext()
        val drawS = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val readS = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        if (!EGL14.eglMakeCurrent(display, encSurface, encSurface, ctx)) return
        GLES20.glViewport(0, 0, rec.width, rec.height)
        drawFxPass(rec.width, rec.height)
        EGLExt.eglPresentationTimeANDROID(display, encSurface, now - rec.startNs)
        EGL14.eglSwapBuffers(display, encSurface)
        EGL14.eglMakeCurrent(display, drawS, readS, ctx)
        GLES20.glViewport(0, 0, viewW, viewH)
    }

    private fun createEncSurface(rec: VideoRecorder) {
        val display = EGL14.eglGetCurrentDisplay()
        val ctx = EGL14.eglGetCurrentContext()
        val ids = IntArray(1)
        EGL14.eglQueryContext(display, ctx, EGL14.EGL_CONFIG_ID, ids, 0)
        val attrs = intArrayOf(EGL14.EGL_CONFIG_ID, ids[0], EGL14.EGL_NONE)
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val num = IntArray(1)
        EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, num, 0)
        val cfg = configs[0]
        if (num[0] == 0 || cfg == null) throw RuntimeException("EGL config topilmadi")
        val surf = EGL14.eglCreateWindowSurface(display, cfg, rec.inputSurface, intArrayOf(EGL14.EGL_NONE), 0)
        if (surf == null || surf == EGL14.EGL_NO_SURFACE) throw RuntimeException("Encoder surface yaratilmadi")
        encSurface = surf
    }

    private fun releaseEncSurface() {
        if (encSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(EGL14.eglGetCurrentDisplay(), encSurface)
            encSurface = EGL14.EGL_NO_SURFACE
        }
    }

    private fun readScreen(): Bitmap {
        val w = viewW
        val h = viewH
        val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        buf.rewind()
        val raw = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        raw.copyPixelsFromBuffer(buf)
        val flip = android.graphics.Matrix().apply { preScale(1f, -1f) }
        val out = Bitmap.createBitmap(raw, 0, 0, w, h, flip, false)
        raw.recycle()
        return out
    }
}
