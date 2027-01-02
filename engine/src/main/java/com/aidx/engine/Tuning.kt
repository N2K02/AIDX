package com.aidx.engine

enum class ColourHelp(val label: String) { NONE("Off"), PROTAN("Red-weak"), DEUTAN("Green-weak"), TRITAN("Blue-weak") }

/** Picture adjustments done on the GPU. They apply to every picture AIDX draws. */
data class PictureLook(
    val brightness: Float = 0f, val contrast: Float = 1f, val saturation: Float = 1f, val gamma: Float = 1f,
    val automatic: Boolean = false, val temperature: Float = 0f, val tint: Float = 0f, val help: ColourHelp = ColourHelp.NONE,
) {
    val changed: Boolean get() = this != PictureLook()
    /** [compare] leaves the left half of the screen as it was. */
    internal fun values(compare: Boolean = false, crop: Crop? = null) = floatArrayOf(
        brightness.coerceIn(-0.5f, 0.5f), contrast.coerceIn(0f, 2f), saturation.coerceIn(0f, 3f), gamma.coerceIn(0.3f, 3f), if (automatic) 1f else 0f,
    ) + ColourMatrix.grade(temperature, tint, help) + floatArrayOf(if (compare) 1f else 0f, crop?.left ?: 0f, crop?.top ?: 0f, crop?.right ?: 0f, crop?.bottom ?: 0f)
}

enum class PicturePreset(val label: String, val look: PictureLook) {
    ORIGINAL("Original", PictureLook()),
    AUTO("Repair", PictureLook(automatic = true)),
    VIVID("Vivid", PictureLook(contrast = 1.08f, saturation = 1.3f)),
    CINEMA("Cinema", PictureLook(contrast = 1.05f, saturation = 0.95f, gamma = 0.95f, temperature = 0.25f)),
    NIGHT("Night", PictureLook(brightness = -0.04f, contrast = 0.92f, gamma = 1.1f, temperature = 0.7f)),
    CLEAR("Dark scenes", PictureLook(gamma = 1.35f, saturation = 1.08f)),
}

/** Row-major 3x3 matrices applied to red, green and blue. */
object ColourMatrix {
    fun grade(temperature: Float, tint: Float, help: ColourHelp): FloatArray {
        val t = temperature.coerceIn(-1f, 1f)
        val g = tint.coerceIn(-1f, 1f)
        // Warm raises red and lowers blue; positive tint adds green. Scaled so white never clips.
        val gains = floatArrayOf(1 + 0.18f * t - 0.05f * g, 1 + 0.10f * g, 1 - 0.22f * t - 0.05f * g)
        val top = gains.max()
        val m = help(help)
        return FloatArray(9) { m[it] * gains[it % 3] / top }
    }

    /** Simulates what a colour-weak eye loses and moves that difference into colours it still sees. Greys stay grey. */
    private fun help(kind: ColourHelp): FloatArray {
        val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val seen = when (kind) {
            ColourHelp.NONE -> return identity
            ColourHelp.PROTAN -> floatArrayOf(0.152286f, 1.052583f, -0.204868f, 0.114503f, 0.786281f, 0.099216f, -0.003882f, -0.048116f, 1.051998f)
            ColourHelp.DEUTAN -> floatArrayOf(0.367322f, 0.860646f, -0.227968f, 0.280085f, 0.672501f, 0.047413f, -0.011820f, 0.042940f, 0.968881f)
            ColourHelp.TRITAN -> floatArrayOf(1.255528f, -0.076749f, -0.178779f, -0.078411f, 0.930809f, 0.147602f, 0.004733f, 0.691367f, 0.303900f)
        }
        val shift = if (kind == ColourHelp.TRITAN) floatArrayOf(1f, 0f, 0.7f, 0f, 1f, 0.7f, 0f, 0f, 0f) else floatArrayOf(0f, 0f, 0f, 0.7f, 1f, 0f, 0.7f, 0f, 1f)
        val lost = FloatArray(9) { identity[it] - seen[it] }
        return FloatArray(9) { i -> identity[i] + (0..2).sumOf { k -> (shift[i / 3 * 3 + k] * lost[k * 3 + i % 3]).toDouble() }.toFloat() }
    }
}

/** Settings that may change while a video plays. Written by the interface, read by the playback threads. */
class Tuning {
    @Volatile var enhance = EnhanceMode.AUTO
    /** What each format costs on this phone, kept between videos. */
    val costs = CostBook()
    @Volatile var look = PictureLook()
    /** What the GPU manages on top of the video chip, kept between videos. */
    val chip = ChipBook()
    /** AIDX's own decoder failed on this video, so it stays out until the next one. */
    @Volatile var refuse = false
    /** Which sound decoder goes first in this video, see [SoundFormats.take]. */
    @Volatile var sound = 0
    val voices = Voices()
    /** Places the sound around the listener. */
    val room = Room()
    /** The brain may improve pictures. */
    @Volatile var brainOn = true
    /** Shows the untouched picture on the left half. */
    @Volatile var compare = false
    /** Android's heat level, 0 (cool) to 6 (shutting down). */
    @Volatile var thermal = 0
    /** Set while saving battery: enhancement pauses without changing the user's choice. */
    @Volatile var saveBattery = false
    @Volatile var chipSaving = false
    @Volatile var plannedChip: ChipWork? = null
    /** The autopilot pauses sharpening and added detail for a moment. */
    @Volatile var rest = false
    @Volatile var restWhy = ""
    /** How strongly the picture is sharpened, 0 to 1. */
    @Volatile var sharpness = Autopilot.NORMAL_SHARPNESS
    /** Black bars inside the video that are cut off. */
    @Volatile var crop: Crop? = null
    /** Evens out loud and quiet sound. */
    val leveller = Leveller()
    /** Where the brain wants the sharpening; null leaves it to the frame-by-frame scheduler. */
    @Volatile var planned: EnhanceStage? = null
    @Volatile var plannedWhy = ""
    /** Asked before AIDX takes a video it could decode. Called on the playback thread. */
    @Volatile var accepts: (Ask) -> Boolean = { true }
    /** A video track AIDX could decode. [chip]: the phone's video chip can decode it as well. */
    class Ask(val codec: Int, val width: Int, val height: Int, val fps: Float, val bitrate: Int, chipCan: () -> Boolean) { val chip by lazy(chipCan) }
    /** Positive: sound is heard later. */
    @Volatile var audioDelayMs = 0
    /** Positive: subtitles appear later. */
    @Volatile var subtitleDelayMs = 0
}

/** Colour details that only the file knows, translated from Media3's numbers to those of the screen stage. */
object FileColour {
    /** 0 unknown, 1 BT.601, 2 BT.709, 3 BT.2020. */
    fun space(media: Int): Int = when (media) { 2 -> 1; 1 -> 2; 6 -> 3; else -> 0 }
    /** 16 PQ, 18 HLG, 0 everything else. */
    fun transfer(media: Int): Int = when (media) { 6 -> 16; 7 -> 18; else -> 0 }
    /** Profiles 1 and 3 have more colour samples than AIDX's VP9 decoder reads. Null when the video is covered. */
    fun vp9Gap(codecs: String?): String? {
        val profile = codecs?.split(',')?.firstOrNull { it.trim().startsWith("vp09.") }?.trim()?.split('.')?.getOrNull(1)?.toIntOrNull() ?: return null
        return if (profile == 1 || profile == 3) "only 4:2:0 colour is covered" else null
    }
}

object DisplayShape {
    /** Size on screen after pixel shape and rotation. */
    fun size(width: Int, height: Int, pixelRatio: Float, degrees: Int): Pair<Int, Int> {
        val w = if (pixelRatio > 0f && pixelRatio != 1f) Math.round(width * pixelRatio).coerceAtLeast(1) else width
        return if (Math.floorMod(degrees, 180) == 90) height to w else w to height
    }
}

/** Counts screen failures in a row; a lasting failure hands the video to Android's decoder. */
class ScreenGuard(private val limit: Int = 30) {
    private var failures = 0
    fun broken(error: String): Boolean { failures = if (error.isEmpty()) 0 else failures + 1; return failures >= limit }
}
