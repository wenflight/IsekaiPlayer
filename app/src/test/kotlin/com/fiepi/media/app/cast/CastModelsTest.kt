package com.fiepi.media.app.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CastModelsTest {

    @Test
    fun `targetDevice prefers activeDevice over selectedDevice and falls back cleanly`() {
        val selected = CastDevice(
            id = "selected-1",
            name = "Selected TV",
            host = "192.168.0.21",
            port = 8921,
            type = CastDeviceType.ISEKAI_CAST
        )
        val active = CastDevice(
            id = "active-1",
            name = "Active Windows",
            host = "192.168.0.22",
            port = 8921,
            type = CastDeviceType.DLNA
        )

        assertNull(CastUiState().targetDevice)
        assertEquals(selected, CastUiState(selectedDevice = selected).targetDevice)
        assertEquals(active, CastUiState(selectedDevice = selected, activeDevice = active).targetDevice)
    }
}
