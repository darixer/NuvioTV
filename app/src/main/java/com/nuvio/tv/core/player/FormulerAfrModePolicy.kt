package com.nuvio.tv.core.player

import kotlin.math.abs
import kotlin.math.max

/**
 * Selects a Formuler/Realtek output mode using the cadence fallback order used by
 * MYTVOnline3's Android 11 AFR path.
 *
 * The physical resolution is intentionally taken from [currentMode] and never
 * changed here. The Android Display API on these boxes exposes a logical mode
 * table that may not describe the active HDMI output.
 *
 * This class is pure policy only. It does not bind to ProductService and cannot
 * change HDMI output by itself.
 */
internal object FormulerAfrModePolicy {

    internal data class OutputMode(
        val name: String,
        val refreshRateHz: Float,
        val width: Int = 0,
        val height: Int = 0
    )

    private const val NTSC_FILM_FPS = 24000f / 1001f
    private const val NTSC_2997_FPS = 30000f / 1001f
    private const val NTSC_5994_FPS = 60000f / 1001f
    private const val CINEMA_24_FPS = 24f
    private const val CINEMA_30_FPS = 30f
    private const val PAL_25_FPS = 25f
    private const val PAL_50_FPS = 50f

    /**
     * Parses ProductService mode names such as "1080P_23" and "3840-2160P_24".
     * The Formuler "23" label represents 24000/1001 Hz, not integer 23 Hz.
     */
    fun parseOutputMode(name: String): OutputMode? {
        val separator = name.lastIndexOf('_')
        if (separator <= 0 || separator == name.lastIndex) return null

        val resolution = name.substring(0, separator)
        val dimensions = when (resolution) {
            "480P", "480I" -> 720 to 480
            "576P", "576I" -> 720 to 576
            "720P" -> 1280 to 720
            "1080P", "1080I" -> 1920 to 1080
            "3840-2160P" -> 3840 to 2160
            "4096-2160P" -> 4096 to 2160
            else -> return null
        }

        val rateCode = name.substring(separator + 1)
        val refreshRate = when (rateCode) {
            "23" -> NTSC_FILM_FPS
            "24" -> CINEMA_24_FPS
            "25" -> PAL_25_FPS
            "29", "2997" -> NTSC_2997_FPS
            "30" -> CINEMA_30_FPS
            "48" -> 48f
            "50" -> PAL_50_FPS
            "59", "5994" -> NTSC_5994_FPS
            "60" -> 60f
            else -> rateCode.toFloatOrNull()?.takeIf { it in 10f..120f } ?: return null
        }

        return OutputMode(
            name = name,
            refreshRateHz = refreshRate,
            width = dimensions.first,
            height = dimensions.second
        )
    }

    /**
     * Returns the best supported mode at the current physical resolution.
     *
     * Mode names are expected to follow the ProductService convention, where
     * the final underscore-separated component identifies the refresh mode.
     */
    fun selectMode(
        currentMode: String,
        supportedModes: Collection<OutputMode>,
        targetFrameRate: Float
    ): String? {
        if (targetFrameRate <= 0f || currentMode.isBlank()) return null

        val separator = currentMode.lastIndexOf('_')
        if (separator <= 0 || separator == currentMode.lastIndex) return null

        val currentResolutionPrefix = currentMode.substring(0, separator)
        val sameResolutionModes = supportedModes.filter { mode ->
            val modeSeparator = mode.name.lastIndexOf('_')
            modeSeparator > 0 &&
                mode.name.substring(0, modeSeparator) == currentResolutionPrefix
        }
        if (sameResolutionModes.isEmpty()) return null

        for (preferredRate in preferredRates(targetFrameRate)) {
            val match = sameResolutionModes
                .filter { matchesRate(it.refreshRateHz, preferredRate) }
                .minByOrNull { abs(it.refreshRateHz - preferredRate) }
            if (match != null) return match.name
        }

        return null
    }

    private fun preferredRates(frameRate: Float): List<Float> = when {
        frameRate in 23.95f..23.99f ->
            listOf(NTSC_FILM_FPS, CINEMA_24_FPS)

        frameRate in 23.99f..24.1f ->
            listOf(CINEMA_24_FPS, NTSC_FILM_FPS)

        frameRate in 24.9f..25.1f ->
            listOf(PAL_50_FPS, PAL_25_FPS)

        frameRate in 29.90f..29.985f ->
            listOf(NTSC_5994_FPS, 60f, NTSC_2997_FPS, CINEMA_30_FPS)

        frameRate in 29.985f..30.1f ->
            listOf(60f, CINEMA_30_FPS)

        else -> listOf(frameRate)
    }

    private fun matchesRate(actual: Float, target: Float): Boolean {
        if (actual <= 0f || target <= 0f) return false
        val tolerance = max(0.08f, target * 0.003f)
        return abs(actual - target) <= tolerance
    }
}
