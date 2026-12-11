package com.droidputter.core.esptool

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TroubleshootTest {
    @Test
    fun silentBoardAfterAFlashLeadsWithResetThenCoversPortCableOtgAndBoot() {
        val steps = Troubleshoot.noBootAfterFlash()
        assertEquals(Troubleshoot.RST, steps.first())  // what fixed it on the bench (2026-12-11)
        assertTrue(steps.containsAll(listOf(Troubleshoot.NATIVE_PORT, Troubleshoot.DATA_CABLE, Troubleshoot.OTG, Troubleshoot.BOOT_REPLUG)))
    }

    @Test
    fun everyFlashFailureKindGetsAChecklist() {
        for (kind in listOf("no_board", "no_permission", "unsupported_chip", "port_busy", "error", null)) {
            assertTrue(Troubleshoot.flashFailed(kind).isNotEmpty(), "kind=$kind")
        }
        assertEquals(listOf(Troubleshoot.ESP32_S3), Troubleshoot.flashFailed("unsupported_chip"))
        assertEquals(Troubleshoot.ALLOW_USB, Troubleshoot.flashFailed("no_permission").first())
        assertTrue(Troubleshoot.flashFailed("no_board").contains(Troubleshoot.OTG))
    }
}
