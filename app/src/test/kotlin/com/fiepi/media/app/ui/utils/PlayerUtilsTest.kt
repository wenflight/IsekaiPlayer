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

package com.fiepi.media.app.ui.utils

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class PlayerUtilsTest {

    @Test
    fun formatRemainingTime_subHour() {
        val duration = 25 * 60 * 1000L
        val position = 10 * 60 * 1000L
        assertEquals("-15:00", formatRemainingTime(position, duration))
    }

    @Test
    fun formatRemainingTime_overOneHour_preservesHourFormat() {
        val duration = 60 * 60 * 1000L
        val position = 10 * 60 * 1000L
        assertEquals("-0:50:00", formatRemainingTime(position, duration))
    }

    @Test
    fun formatRemainingTime_clampsAtZeroWhenPositionExceedsDuration() {
        val duration = 10 * 60 * 1000L
        val position = 12 * 60 * 1000L
        assertEquals("-00:00", formatRemainingTime(position, duration))
    }

    @Test
    fun formatEndTime_normalSpeed() {
        val now = Instant.parse("2026-12-02T10:00:00Z").toEpochMilli()
        val duration = 30 * 60 * 1000L
        val position = 10 * 60 * 1000L
        assertEquals(
            "10:20",
            formatEndTime(now, position, duration, playbackSpeed = 1.0f, zoneId = ZoneId.of("UTC"))
        )
    }

    @Test
    fun formatEndTime_doubleSpeed() {
        val now = Instant.parse("2026-12-02T10:00:00Z").toEpochMilli()
        val duration = 30 * 60 * 1000L
        val position = 10 * 60 * 1000L
        assertEquals(
            "10:10",
            formatEndTime(now, position, duration, playbackSpeed = 2.0f, zoneId = ZoneId.of("UTC"))
        )
    }

    @Test
    fun formatEndTime_halfSpeed() {
        val now = Instant.parse("2026-12-02T10:00:00Z").toEpochMilli()
        val duration = 20 * 60 * 1000L
        val position = 10 * 60 * 1000L
        assertEquals(
            "10:20",
            formatEndTime(now, position, duration, playbackSpeed = 0.5f, zoneId = ZoneId.of("UTC"))
        )
    }

    @Test
    fun formatEndTime_midnightRollover() {
        val now = Instant.parse("2026-12-02T23:50:00Z").toEpochMilli()
        val duration = 25 * 60 * 1000L
        val position = 0L
        assertEquals(
            "00:15",
            formatEndTime(now, position, duration, playbackSpeed = 1.0f, zoneId = ZoneId.of("UTC"))
        )
    }

    @Test
    fun formatEndTime_invalidSpeedFallsBackToOneX() {
        val now = Instant.parse("2026-12-02T10:00:00Z").toEpochMilli()
        val duration = 25 * 60 * 1000L
        val position = 5 * 60 * 1000L
        val utc = ZoneId.of("UTC")
        assertEquals("10:20", formatEndTime(now, position, duration, playbackSpeed = 0f, zoneId = utc))
        assertEquals("10:20", formatEndTime(now, position, duration, playbackSpeed = Float.NaN, zoneId = utc))
    }

    @Test
    fun formatEndTime_positionAtOrPastDurationReturnsCurrentTime() {
        val now = Instant.parse("2026-12-02T10:05:00Z").toEpochMilli()
        val duration = 20 * 60 * 1000L
        assertEquals(
            "10:05",
            formatEndTime(now, positionMillis = duration + 5000L, durationMillis = duration, zoneId = ZoneId.of("UTC"))
        )
    }
}
