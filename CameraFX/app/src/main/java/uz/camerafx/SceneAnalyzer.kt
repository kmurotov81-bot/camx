package uz.camerafx

import android.os.SystemClock
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Kadrni ~4 marta/soniya tahlil qiladi:
 *  - piksel statistikasi (yorug'lik, rang, kontur, harakat)
 *  - ML Kit Image Labeling (kadrda nima borligi: yuz, taom, osmon, qor ...)
 * Natija: SceneResult
 */
class SceneAnalyzer(private val onResult: (SceneResult) -> Unit) : ImageAnalysis.Analyzer {

    private val labeler = try {
        ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.5f).build())
    } catch (e: Throwable) {
        null
    }

    @Volatile private var labels: Map<String, Float> = emptyMap()
    @Volatile private var labelsAt = 0L
    @Volatile private var labeling = false
    private var lastRun = 0L
    private var lastLabelRun = 0L
    private var emaY = -1f
    private var light = Light.NORMAL
    private var prevGrid: IntArray? = null

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    override fun analyze(image: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRun < 250) {
            image.close()
            return
        }
        lastRun = now

        val stats = try {
            computeStats(image)
        } catch (e: Exception) {
            image.close()
            return
        }

        var closeNow = true
        val media = image.image
        if (labeler != null && media != null && !labeling && now - lastLabelRun > 900) {
            try {
                labeling = true
                lastLabelRun = now
                val input = InputImage.fromMediaImage(media, image.imageInfo.rotationDegrees)
                labeler.process(input)
                    .addOnSuccessListener { res ->
                        labels = res.associate { it.text.lowercase(Locale.ROOT) to it.confidence }
                        labelsAt = SystemClock.elapsedRealtime()
                    }
                    .addOnCompleteListener {
                        labeling = false
                        image.close()
                    }
                closeNow = false
            } catch (e: Exception) {
                labeling = false
            }
        }
        if (closeNow) image.close()

        onResult(classify(stats, now))
    }

    /** ML Kit resurslarini bo'shatadi */
    fun close() {
        try { labeler?.close() } catch (e: Exception) {}
    }

    private fun computeStats(image: ImageProxy): Stats {
        val w = image.width
        val h = image.height
        val yp = image.planes[0]
        val up = image.planes[1]
        val vp = image.planes[2]
        val yb = yp.buffer
        val ub = up.buffer
        val vb = vp.buffer
        val step = 8
        val gw = (w - 4) / step
        val gh = h / step
        val grid = IntArray(gw * gh)
        val prev = prevGrid?.takeIf { it.size == grid.size }

        var n = 0
        var sum = 0L
        var sumSq = 0L
        var dark = 0
        var bright = 0
        var sat = 0L
        var skin = 0
        var green = 0
        var blue = 0
        var warm = 0
        var edge = 0L
        var motion = 0L

        for (gy in 0 until gh) {
            val py = gy * step
            for (gx in 0 until gw) {
                val px = gx * step
                val yv = yb.get(py * yp.rowStride + px * yp.pixelStride).toInt() and 0xFF
                val yn = yb.get(py * yp.rowStride + (px + 3) * yp.pixelStride).toInt() and 0xFF
                val u = ub.get((py / 2) * up.rowStride + (px / 2) * up.pixelStride).toInt() and 0xFF
                val v = vb.get((py / 2) * vp.rowStride + (px / 2) * vp.pixelStride).toInt() and 0xFF
                val idx = gy * gw + gx
                grid[idx] = yv
                n++
                sum += yv
                sumSq += (yv * yv).toLong()
                if (yv < 50) dark++
                if (yv > 200) bright++
                edge += abs(yv - yn)
                sat += abs(u - 128) + abs(v - 128)
                if (u in 77..127 && v in 133..173 && yv > 60) skin++
                if (u < 122 && v < 122 && yv > 40) green++
                if (u > 135 && v < 125) blue++
                if (v > 142 && u < 125) warm++
                if (prev != null) motion += abs(yv - prev[idx])
            }
        }
        prevGrid = grid
        val nf = max(1, n).toFloat()
        val mean = sum / nf
        val std = sqrt(max(0f, sumSq / nf - mean * mean))
        return Stats(
            meanY = mean,
            stdY = std,
            darkFrac = dark / nf,
            brightFrac = bright / nf,
            sat = sat / nf,
            skinFrac = skin / nf,
            greenFrac = green / nf,
            blueFrac = blue / nf,
            warmFrac = warm / nf,
            edge = edge / nf,
            motion = motion / nf
        )
    }

    private fun classify(st: Stats, now: Long): SceneResult {
        emaY = if (emaY < 0f) st.meanY else emaY * 0.6f + st.meanY * 0.4f
        light = when (light) {
            Light.NIGHT -> if (emaY > 58f) Light.LOW else Light.NIGHT
            Light.LOW -> if (emaY < 38f) Light.NIGHT else if (emaY > 92f) Light.NORMAL else Light.LOW
            Light.NORMAL -> if (emaY < 70f) Light.LOW else if (emaY > 185f) Light.BRIGHT else Light.NORMAL
            Light.BRIGHT -> if (emaY < 165f) Light.NORMAL else Light.BRIGHT
        }
        val backlit = st.brightFrac > 0.20f && st.darkFrac > 0.25f

        val lb = if (SystemClock.elapsedRealtime() - labelsAt < 4000) labels else emptyMap()

        fun score(vararg keys: String): Float {
            var best = 0f
            for ((label, conf) in lb) {
                val words = label.split(' ', '-')
                if (keys.any { k -> words.contains(k) } && conf > best) best = conf
            }
            return best
        }

        val face = score(
            "face", "selfie", "smile", "skin", "hair", "hairstyle", "beard", "eyebrow", "forehead",
            "cheek", "chin", "lip", "nose", "person", "facial", "eyelash", "neck", "shoulder"
        )
        val food = score(
            "food", "dish", "cuisine", "meal", "fruit", "vegetable", "dessert", "cake", "pizza", "drink",
            "breakfast", "lunch", "dinner", "baked", "salad", "bread", "coffee", "tableware", "ingredient", "snack"
        )
        val pet = score("cat", "dog", "pet", "bird", "horse", "mammal", "fur", "puppy", "kitten", "animal", "whiskers", "snout", "paw", "fish", "rabbit")
        val sunset = score("sunset", "sunrise", "dusk", "afterglow", "twilight", "horizon", "dawn")
        val snow = score("snow", "winter", "freezing", "blizzard", "ice", "glacier", "frost")
        val water = score("sea", "ocean", "beach", "water", "lake", "river", "coast", "shore", "wave", "waterfall")
        val nature = score("plant", "flower", "tree", "grass", "leaf", "forest", "garden", "petal", "jungle", "nature", "landscape", "mountain", "meadow", "vegetation", "shrub", "field")
        val sky = score("sky", "cloud", "atmosphere", "cumulus", "daytime")
        val city = score("building", "skyscraper", "city", "architecture", "tower", "bridge", "street", "road", "urban", "metropolis", "facade", "downtown", "house", "town", "landmark", "cityscape")
        val vehicle = score("car", "vehicle", "wheel", "motorcycle", "bicycle", "truck", "bus", "tire", "automotive", "airplane", "aircraft", "train", "boat")
        val party = score("fireworks", "concert", "stage", "nightclub", "disco", "party", "festival", "laser", "neon", "crowd")
        val text = score("text", "document", "paper", "book", "font", "handwriting", "whiteboard", "newspaper", "receipt", "page", "menu", "poster", "screenshot", "writing", "signage")
        val indoor = score("room", "furniture", "interior", "ceiling", "couch", "table", "floor", "wall", "kitchen", "bedroom", "office", "desk", "chair", "shelf", "curtain")

        val scene = when {
            text >= .6f || (st.edge > 20f && st.sat < 10f && st.meanY > 120f) -> Scene.TEXT
            face >= .6f || st.skinFrac > .35f -> Scene.PORTRAIT
            party >= .6f -> Scene.PARTY
            food >= .65f -> Scene.FOOD
            pet >= .65f -> Scene.PET
            sunset >= .5f -> Scene.SUNSET
            snow >= .6f -> Scene.SNOW
            water >= .6f -> Scene.WATER
            nature >= .6f || st.greenFrac > .35f -> Scene.NATURE
            city >= .6f -> Scene.CITY
            vehicle >= .6f -> Scene.VEHICLE
            sky >= .6f || st.blueFrac > .45f -> Scene.SKY
            indoor >= .6f -> Scene.INDOOR
            else -> Scene.GENERIC
        }
        val top = lb.maxByOrNull { it.value }?.let { "${it.key} ${(it.value * 100).toInt()}%" }
        return SceneResult(scene, light, backlit, st, top)
    }
}
