package uz.camerafx

import android.hardware.camera2.CameraMetadata
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

enum class Scene(val title: String) {
    PORTRAIT("👤 Portret"),
    FOOD("🍽 Taom"),
    PET("🐾 Hayvon"),
    NATURE("🌿 Tabiat"),
    SKY("☁️ Osmon"),
    SUNSET("🌅 Quyosh botishi"),
    WATER("🌊 Suv / sohil"),
    SNOW("❄️ Qor"),
    CITY("🏙 Shahar"),
    VEHICLE("🚗 Transport"),
    PARTY("🎆 Bayram / sahna"),
    TEXT("📄 Hujjat / matn"),
    INDOOR("🏠 Xona"),
    GENERIC("✨ Umumiy sahna")
}

enum class Light(val title: String) {
    NIGHT("tun"),
    LOW("qorong'i"),
    NORMAL("yorug'"),
    BRIGHT("juda yorug'")
}

class Stats(
    val meanY: Float,
    val stdY: Float,
    val darkFrac: Float,
    val brightFrac: Float,
    val sat: Float,
    val skinFrac: Float,
    val greenFrac: Float,
    val blueFrac: Float,
    val warmFrac: Float,
    val edge: Float,
    val motion: Float
)

class SceneResult(
    val scene: Scene,
    val light: Light,
    val backlit: Boolean,
    val stats: Stats,
    val topLabel: String?
)

/** fx: 11 ta effekt kuchi (CameraRenderer.FX_NAMES tartibida), grade: [ekspozitsiya, kontrast, to'yinganlik, iliqlik] */
class Look(val fx: FloatArray, val grade: FloatArray)

/** Kamera apparat sozlamalari */
class CamSettings(
    val evStops: Float,
    val sceneMode: Int?,
    val awbMode: Int?,
    val highQualityNoise: Boolean,
    val summary: String
) {
    companion object {
        val NEUTRAL = CamSettings(0f, null, null, false, "")
    }
}

object Presets {

    private fun fx(
        rang: Float = 0f, glow: Float = 0f, rgb: Float = 0f, vig: Float = 0f,
        grain: Float = 0f, vhs: Float = 0f, leak: Float = 0f, spark: Float = 0f,
        snow: Float = 0f, wave: Float = 0f, neon: Float = 0f
    ) = floatArrayOf(rang, glow, rgb, vig, grain, vhs, leak, spark, snow, wave, neon)

    private fun grade(exp: Float = 0f, con: Float = 0f, sat: Float = 0f, warm: Float = 0f) =
        floatArrayOf(exp, con, sat, warm)

    fun base(s: Scene): Look = when (s) {
        Scene.PORTRAIT -> Look(fx(rang = .55f, glow = .45f, vig = .45f, leak = .2f, grain = .15f), grade(0.04f, -0.04f, 0.05f, 0.08f))
        Scene.FOOD -> Look(fx(rang = 1f, glow = .3f, vig = .4f), grade(0.05f, 0.12f, 0.35f, 0.10f))
        Scene.PET -> Look(fx(rang = .7f, glow = .3f, vig = .4f, grain = .1f), grade(0.03f, 0.08f, 0.20f, 0.05f))
        Scene.NATURE -> Look(fx(rang = .9f, glow = .35f, vig = .35f, grain = .1f), grade(0.02f, 0.10f, 0.30f, 0f))
        Scene.SKY -> Look(fx(rang = .8f, glow = .2f, vig = .3f), grade(0f, 0.15f, 0.20f, -0.05f))
        Scene.SUNSET -> Look(fx(rang = 1f, glow = .6f, vig = .5f, leak = .6f, spark = .15f), grade(0f, 0.10f, 0.30f, 0.15f))
        Scene.WATER -> Look(fx(rang = .8f, glow = .4f, vig = .25f, leak = .3f), grade(0.02f, 0.08f, 0.25f, -0.05f))
        Scene.SNOW -> Look(fx(rang = .6f, glow = .4f, vig = .25f, snow = .8f), grade(0f, 0.10f, 0.05f, -0.08f))
        Scene.CITY -> Look(fx(rang = 1f, glow = .5f, rgb = .3f, vig = .5f, grain = .2f, neon = .3f), grade(0f, 0.20f, 0.15f, -0.03f))
        Scene.VEHICLE -> Look(fx(rang = 1f, glow = .3f, rgb = .25f, vig = .4f), grade(0f, 0.20f, 0.20f, 0f))
        Scene.PARTY -> Look(fx(rang = .8f, glow = .8f, rgb = .4f, vig = .4f, leak = .5f, spark = .8f, neon = .6f, vhs = .15f), grade(0.02f, 0.15f, 0.30f, 0f))
        Scene.TEXT -> Look(fx(rang = .25f), grade(0.03f, 0.25f, -0.05f, 0f))
        Scene.INDOOR -> Look(fx(rang = .7f, glow = .35f, vig = .35f, leak = .15f, grain = .1f), grade(0.05f, 0.08f, 0.12f, -0.05f))
        Scene.GENERIC -> Look(fx(rang = .7f, glow = .3f, vig = .4f, grain = .12f), grade(0.02f, 0.08f, 0.15f, 0f))
    }

    /** Sahna + yorug'lik asosida yakuniy "look" */
    fun look(r: SceneResult): Look {
        val b = base(r.scene)
        val f = b.fx.copyOf()
        val g = b.grade.copyOf()
        // indekslar: 0 Rang, 1 Yaltiroq, 2 RGB, 3 Vinyeta, 4 Don, 5 VHS, 6 Nur, 7 Uchqun, 8 Qor, 9 To'lqin, 10 Neon
        when (r.light) {
            Light.NIGHT -> {
                f[4] = 0f
                f[1] = min(1.2f, f[1] + .3f)
                f[3] *= .7f
                g[0] += .12f
                g[1] -= .03f
                if (r.scene == Scene.CITY || r.scene == Scene.GENERIC || r.scene == Scene.INDOOR ||
                    r.scene == Scene.PARTY || r.scene == Scene.VEHICLE
                ) f[7] = max(f[7], .3f)
            }
            Light.LOW -> {
                f[4] *= .3f
                g[0] += .06f
            }
            Light.BRIGHT -> {
                f[1] *= .6f
                g[0] -= .03f
                g[1] += .05f
            }
            Light.NORMAL -> {}
        }
        if (r.backlit) {
            g[0] += .08f
            g[1] -= .08f
            f[3] *= .6f
        }
        for (i in f.indices) f[i] = f[i].coerceIn(0f, 1.5f)
        for (i in g.indices) g[i] = g[i].coerceIn(-0.5f, 0.5f)
        return Look(f, g)
    }

    /** Sahna asosida kamera apparat sozlamalari */
    fun camera(r: SceneResult, video: Boolean): CamSettings {
        var ev = when (r.light) {
            Light.NIGHT -> 1.0f
            Light.LOW -> 0.5f
            Light.NORMAL -> 0f
            Light.BRIGHT -> -0.5f
        }
        ev += when (r.scene) {
            Scene.SNOW -> 0.5f
            Scene.WATER -> 0.2f
            Scene.SUNSET -> -0.4f
            Scene.PORTRAIT -> 0.15f
            Scene.FOOD -> 0.1f
            Scene.PARTY -> -0.3f
            else -> 0f
        }
        if (r.backlit) ev += 0.4f
        ev = ev.coerceIn(-1.5f, 1.5f)

        val sceneMode: Int? = when {
            !video && r.light == Light.NIGHT -> CameraMetadata.CONTROL_SCENE_MODE_NIGHT
            !video && r.backlit -> CameraMetadata.CONTROL_SCENE_MODE_HDR
            r.scene == Scene.PORTRAIT -> CameraMetadata.CONTROL_SCENE_MODE_FACE_PRIORITY
            else -> null
        }
        val awb: Int? = if (r.scene == Scene.SUNSET) CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT else null
        val nr = r.light == Light.NIGHT || r.light == Light.LOW

        val parts = mutableListOf(String.format(Locale.US, "EV %+.1f", ev))
        when (sceneMode) {
            CameraMetadata.CONTROL_SCENE_MODE_NIGHT -> parts += "Tun rejimi"
            CameraMetadata.CONTROL_SCENE_MODE_HDR -> parts += "HDR"
            CameraMetadata.CONTROL_SCENE_MODE_FACE_PRIORITY -> parts += "Yuz fokusi"
        }
        if (awb != null) parts += "Oq balans: quyosh"
        if (nr) parts += "Shovqin↓"
        return CamSettings(ev, sceneMode, awb, nr, parts.joinToString(" · "))
    }
}
