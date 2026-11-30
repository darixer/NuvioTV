package com.nuvio.tv.core.player

import com.nuvio.tv.core.player.FormulerAfrModePolicy.OutputMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FormulerAfrModePolicyTest {

    private val film23976 = 24000f / 1001f
    private val ntsc2997 = 30000f / 1001f
    private val ntsc5994 = 60000f / 1001f

    @Test
    fun `23976 prefers native film rate then falls back to 24`() {
        val modes = listOf(
            OutputMode("1080P_24", 24f),
            OutputMode("1080P_23", film23976),
            OutputMode("3840-2160P_23", film23976)
        )

        assertEquals(
            "1080P_23",
            FormulerAfrModePolicy.selectMode("1080P_60", modes, film23976)
        )
    }

    @Test
    fun `23976 falls back to 24 when native mode is unavailable`() {
        val modes = listOf(
            OutputMode("1080P_24", 24f),
            OutputMode("3840-2160P_23", film23976)
        )

        assertEquals(
            "1080P_24",
            FormulerAfrModePolicy.selectMode("1080P_60", modes, film23976)
        )
    }

    @Test
    fun `2997 tries 5994 then 60 before native 2997 and 30`() {
        val modes = listOf(
            OutputMode("1080P_30", 30f),
            OutputMode("1080P_29", ntsc2997),
            OutputMode("1080P_60", 60f),
            OutputMode("1080P_5994", ntsc5994)
        )

        assertEquals(
            "1080P_5994",
            FormulerAfrModePolicy.selectMode("1080P_50", modes, ntsc2997)
        )
    }

    @Test
    fun `2997 falls through to native 2997 when doubled rates are unavailable`() {
        val modes = listOf(
            OutputMode("1080P_30", 30f),
            OutputMode("1080P_29", ntsc2997)
        )

        assertEquals(
            "1080P_29",
            FormulerAfrModePolicy.selectMode("1080P_60", modes, ntsc2997)
        )
    }

    @Test
    fun `25 prefers 50 before native 25`() {
        val modes = listOf(
            OutputMode("1080P_25", 25f),
            OutputMode("1080P_50", 50f)
        )

        assertEquals(
            "1080P_50",
            FormulerAfrModePolicy.selectMode("1080P_60", modes, 25f)
        )
    }

    @Test
    fun `30 prefers 60 before native 30`() {
        val modes = listOf(
            OutputMode("1080P_30", 30f),
            OutputMode("1080P_60", 60f)
        )

        assertEquals(
            "1080P_60",
            FormulerAfrModePolicy.selectMode("1080P_50", modes, 30f)
        )
    }

    @Test
    fun `selection never changes the currently active resolution`() {
        val modes = listOf(
            OutputMode("1080P_23", film23976),
            OutputMode("3840-2160P_23", film23976)
        )

        assertEquals(
            "1080P_23",
            FormulerAfrModePolicy.selectMode("1080P_60", modes, film23976)
        )
        assertEquals(
            "3840-2160P_23",
            FormulerAfrModePolicy.selectMode("3840-2160P_60", modes, film23976)
        )
    }

    @Test
    fun `no same resolution cadence match returns null instead of changing resolution`() {
        val modes = listOf(OutputMode("3840-2160P_23", film23976))

        assertNull(
            FormulerAfrModePolicy.selectMode("1080P_60", modes, film23976)
        )
    }

    @Test
    fun `malformed current mode is rejected`() {
        assertNull(
            FormulerAfrModePolicy.selectMode(
                currentMode = "1080P",
                supportedModes = listOf(OutputMode("1080P_23", film23976)),
                targetFrameRate = film23976
            )
        )
    }

    @Test
    fun `unknown cadence requests only that exact cadence`() {
        val modes = listOf(
            OutputMode("1080P_50", 50f),
            OutputMode("1080P_60", 60f)
        )

        assertEquals(
            "1080P_50",
            FormulerAfrModePolicy.selectMode("1080P_60", modes, 50f)
        )
    }

    @Test
    fun `Formuler output labels parse fractional rates and physical dimensions`() {
        val fullHdFilm = FormulerAfrModePolicy.parseOutputMode("1080P_23")
        val uhd24 = FormulerAfrModePolicy.parseOutputMode("3840-2160P_24")
        val fullHd5994 = FormulerAfrModePolicy.parseOutputMode("1080P_59")

        assertEquals(1920, fullHdFilm?.width)
        assertEquals(1080, fullHdFilm?.height)
        assertEquals(film23976, fullHdFilm?.refreshRateHz ?: 0f, 0.001f)
        assertEquals(3840, uhd24?.width)
        assertEquals(2160, uhd24?.height)
        assertEquals(24f, uhd24?.refreshRateHz ?: 0f, 0.001f)
        assertEquals(ntsc5994, fullHd5994?.refreshRateHz ?: 0f, 0.001f)
    }

    @Test
    fun `unknown Formuler resolution labels are rejected`() {
        assertNull(FormulerAfrModePolicy.parseOutputMode("7680-4320P_60"))
        assertNull(FormulerAfrModePolicy.parseOutputMode("1080P_"))
    }
}
