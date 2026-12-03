package com.fiepi.media.cast.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class CastProtocolTest {

    @Test
    fun castLoadRequest_roundTrip() {
        val original = CastLoadRequest(
            title = "Test Episode [01].mkv",
            videoUrl = "http://192.168.1.10:9000/cast/abc/video/ep01.mkv",
            positionMs = 123_456L,
            playbackSpeed = 1.25f,
            subtitles = listOf(
                CastSubtitlePayload(
                    id = "0",
                    url = "http://192.168.1.10:9000/cast/abc/subtitle/0/ep01.ass",
                    title = "ep01.ass",
                    language = "zh",
                    extension = "ass"
                )
            ),
            selectedSubtitleUrl = "http://192.168.1.10:9000/cast/abc/subtitle/0/ep01.ass",
            selectedEmbeddedSubId = null,
            selectedAudioId = 2,
            subtitleDelayMs = -500L,
            videoScaleMode = "fill"
        )

        val encoded = CastJson.encodeToString(CastLoadRequest.serializer(), original)
        val decoded = CastJson.decodeFromString(CastLoadRequest.serializer(), encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun castCommandRequest_roundTrip() {
        val cmd = CastCommandRequest(
            action = "add_subtitle",
            subtitleUrl = "http://192.168.1.10:9000/cast/abc/subtitle/1/sub.srt",
            subtitleTitle = "sub.srt",
            subtitleLang = "en",
            decoderMode = "copy"
        )
        val encoded = CastJson.encodeToString(CastCommandRequest.serializer(), cmd)
        val decoded = CastJson.decodeFromString(CastCommandRequest.serializer(), encoded)
        assertEquals(cmd, decoded)
    }

    @Test
    fun castPlaybackState_roundTrip() {
        val state = CastPlaybackState(
            state = "playing",
            title = "Movie.mkv",
            positionMs = 45_000L,
            durationMs = 1_800_000L,
            isPlaying = true,
            isBuffering = false,
            playbackSpeed = 1.5f,
            volume = 80,
            subtitleDelayMs = 200L,
            videoScaleMode = "fit",
            audioTracks = listOf(CastTrackInfo(id = 1, type = "audio", title = "Japanese", language = "jpn", selected = true)),
            subtitleTracks = listOf(CastTrackInfo(id = 2, type = "sub", title = "CHS", language = "chi", selected = true, external = true, codec = "ass")),
            decoderMode = "copy",
            hwdecCurrent = "mediacodec-copy",
            errorMessage = null
        )
        val encoded = CastJson.encodeToString(CastPlaybackState.serializer(), state)
        val decoded = CastJson.decodeFromString(CastPlaybackState.serializer(), encoded)
        assertEquals(state, decoded)
    }
}
