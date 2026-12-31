package com.nuvio.app.features.player

import com.nuvio.app.features.streams.SmartStreamQuality
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IosPlayerTest {
    private val dolby = AndroidPlaybackEngine.ExoPlayer
    private val mpv = AndroidPlaybackEngine.Libmpv

    private fun engine(
        settings: PlayerSettingsUiState = PlayerSettingsUiState(),
        dolbyStream: Boolean = true,
        anime: Boolean = false,
        needsMpv: Boolean = false,
    ) = resolveIosPlaybackEngine(settings, dolbyStream, anime, needsMpv)

    @Test
    fun automaticPlaysOnlyDolbyVideosInTheDolbyPlayer() {
        assertEquals(dolby, engine())
        assertEquals(mpv, engine(dolbyStream = false))
    }

    @Test
    fun automaticKeepsPictureControlsAndMotionSmoothing() {
        assertEquals(mpv, engine(PlayerSettingsUiState(iosBrightness = 5)))
        assertEquals(mpv, engine(PlayerSettingsUiState(iosDebandEnabled = true)))
        val smoothing = PlayerSettingsUiState(iosInterpolationEnabled = true, iosInterpolationAllMedia = false)
        assertEquals(dolby, engine(smoothing))
        assertEquals(mpv, engine(smoothing, anime = true))
        assertEquals(mpv, engine(smoothing.copy(iosInterpolationAllMedia = true)))
    }

    @Test
    fun chosenPlayerWinsUnlessTheVideoNeedsMpv() {
        assertEquals(mpv, engine(PlayerSettingsUiState(iosPlayer = IosPlayer.Mpv)))
        val always = PlayerSettingsUiState(iosPlayer = IosPlayer.Dolby, iosBrightness = 5)
        assertEquals(dolby, engine(always, dolbyStream = false))
        assertEquals(mpv, engine(always, needsMpv = true))
    }

    @Test
    fun readsDolbyFromFileNames() {
        assertTrue(SmartStreamQuality.isDolby("Show.S01E01.2160p.WEB-DL.DV.HDR.H.265.mkv"))
        assertTrue(SmartStreamQuality.isDolby("Movie.2024.1080p.DDP5.1.Atmos.H.264.mkv"))
        assertTrue(SmartStreamQuality.isDolby("Movie 2024 Dolby Vision"))
        assertFalse(SmartStreamQuality.isDolby("Movie.2024.1080p.DDP5.1.H.264.mkv"))
        assertFalse(SmartStreamQuality.isDolby("Movie.2024.DVDRip.x264.mkv"))
    }

    @Test
    fun unknownStoredPlayerIsAutomatic() {
        assertEquals(IosPlayer.Automatic, IosPlayer.fromStoredName(null))
        assertEquals(IosPlayer.Automatic, IosPlayer.fromStoredName("Gone"))
        assertEquals(IosPlayer.Mpv, IosPlayer.fromStoredName("Mpv"))
    }
}
