/*
 * IsekaiPlayer - Sovereign above myriad realms; shatter every mortal cipher.
 * Copyright (C) 2026 onlymash
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.fiepi.media.app.activity

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExternalPlaybackRequestTest {

    @Test
    fun `parseExternalPlaybackPayload reads Moonfin title position subs and headers`() {
        val extras = RawExternalPlaybackExtras(
            title = "Episode 01",
            forceName = "Fallback Title",
            fileName = "Show.S01E01.mkv",
            positionRaw = 123_456,
            fromStart = false,
            returnResult = true,
            bundleHeaders = mapOf("Authorization" to "Bearer token123", "User-Agent" to "Moonfin"),
            subUrls = listOf(
                "https://jellyfin.local/Videos/1/Subtitles/2/Stream.srt",
                "https://jellyfin.local/Videos/1/Subtitles/3/Stream.ass",
                "https://jellyfin.local/Videos/1/Subtitles/2/Stream.srt"
            ),
            subNames = listOf("Chinese (Simplified)", "English ASS"),
            subFilenames = listOf("chi", "eng")
        )

        val parsed = parseExternalPlaybackPayload(extras) { "Fallback" }

        assertEquals("Episode 01", parsed.title)
        assertEquals(123_456L, parsed.startPositionMs)
        assertTrue(parsed.returnResult)
        assertEquals(mapOf("Authorization" to "Bearer token123", "User-Agent" to "Moonfin"), parsed.headers)
        assertEquals(2, parsed.subtitles.size)

        assertEquals("https://jellyfin.local/Videos/1/Subtitles/2/Stream.srt", parsed.subtitles[0].url)
        assertEquals("Chinese (Simplified)", parsed.subtitles[0].title)
        assertEquals("chi", parsed.subtitles[0].language)
        assertEquals("srt", parsed.subtitles[0].extension)

        assertEquals("https://jellyfin.local/Videos/1/Subtitles/3/Stream.ass", parsed.subtitles[1].url)
        assertEquals("English ASS", parsed.subtitles[1].title)
        assertEquals("eng", parsed.subtitles[1].language)
        assertEquals("ass", parsed.subtitles[1].extension)
    }

    @Test
    fun `parseExternalPositionMs handles position startfrom and from_start flags`() {
        assertEquals(5000L, parseExternalPositionMs(positionRaw = 5000, startFromRaw = 1000, fromStart = true))
        assertEquals(8000L, parseExternalPositionMs(positionRaw = null, startFromRaw = 8000L, fromStart = true))
        assertEquals(9000L, parseExternalPositionMs(positionRaw = "9000", startFromRaw = null, fromStart = false))
        assertEquals(0L, parseExternalPositionMs(positionRaw = null, startFromRaw = null, fromStart = true))
        assertNull(parseExternalPositionMs(positionRaw = null, startFromRaw = null, fromStart = false))
        assertNull(parseExternalPositionMs(positionRaw = -1, startFromRaw = null, fromStart = false))
    }

    @Test
    fun `parseExternalSubtitles falls back to subtitles_location when subs is empty`() {
        val subs = parseExternalSubtitles(
            subUrls = emptyList(),
            subNames = emptyList(),
            subFilenames = emptyList(),
            fallbackSubtitleLocation = "https://jellyfin.local/sub/movie.zh.vtt"
        )

        assertEquals(1, subs.size)
        assertEquals("https://jellyfin.local/sub/movie.zh.vtt", subs[0].url)
        assertEquals("zh", subs[0].language)
        assertEquals("vtt", subs[0].extension)
    }

    @Test
    fun `parseExternalPlaybackPayload falls back through forcename filename and provider`() {
        val fromForceName = parseExternalPlaybackPayload(
            RawExternalPlaybackExtras(forceName = "Forced Title", fileName = "movie.mkv")
        ) { "Provider" }
        assertEquals("Forced Title", fromForceName.title)

        val fromFileName = parseExternalPlaybackPayload(
            RawExternalPlaybackExtras(fileName = "Awesome.Movie.2026.mkv")
        ) { "Provider" }
        assertEquals("Awesome.Movie.2026", fromFileName.title)
        assertFalse(fromFileName.returnResult)

        val fromProvider = parseExternalPlaybackPayload(RawExternalPlaybackExtras()) { "Provider Title" }
        assertEquals("Provider Title", fromProvider.title)
    }

    @Test
    fun `parseExternalHeaders supports both bundle and MX string array headers`() {
        val headers = parseExternalHeaders(
            bundleHeaders = mapOf("X-Emby-Token" to "abc"),
            arrayHeaders = arrayOf("Referer", "https://example.com", "EmptyKey", "", "DanglingKey")
        )
        assertEquals(
            mapOf("X-Emby-Token" to "abc", "Referer" to "https://example.com"),
            headers
        )
    }

    @Test
    fun `buildExternalResultFields generates Moonfin and MX compatible result fields`() {
        val completedFields = buildExternalResultFields(
            positionMs = 7_200_000L,
            durationMs = 7_200_000L,
            completed = true
        )
        assertEquals(ACTION_MX_RESULT_VIEW, completedFields.action)
        assertEquals(7_200_000, completedFields.positionInt)
        assertEquals(7_200_000L, completedFields.extraPositionMs)
        assertEquals(7_200_000, completedFields.durationInt)
        assertEquals("playback_completion", completedFields.endBy)

        val userExitedFields = buildExternalResultFields(
            positionMs = 45_123L,
            durationMs = 0L,
            completed = false
        )
        assertEquals(45_123, userExitedFields.positionInt)
        assertEquals(45_123L, userExitedFields.extraPositionMs)
        assertNull(userExitedFields.durationInt)
        assertEquals("user", userExitedFields.endBy)
    }
}
