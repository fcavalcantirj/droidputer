package com.droidputter.core.esptool

/**
 * The checklist the app shows when a flash fails or a flashed board does not come up (Felipe, 2026-12-11: "whenever a
 * boot doesn't work, a troubleshoot appears with everything: check OTG, check cable, etc."). Ordered by what fixed it
 * on real hardware first: on 2026-12-11 a board flashed from BOOT-button download mode stayed silent until RST.
 */
object Troubleshoot {
    const val RST = "Press the board's RST (reset) button once. A board put into download mode with BOOT waits there until it is reset."
    const val NATIVE_PORT = "Plug into the board's native USB port (often labelled USB), not the COM / UART port: the COM port's chip cannot link to the phone."
    const val DATA_CABLE = "Use a USB cable that carries data. Many cables only charge: the board lights up but the phone never sees it."
    const val OTG = "Turn on OTG in the phone's settings. Some phones switch it off again after a few idle minutes."
    const val BOOT_REPLUG = "Still nothing: hold the board's BOOT button, unplug and replug it, release BOOT, then flash again."
    const val ESP32_S3 = "The board must be an ESP32-S3 (StampS3, Cardputer, or an ESP32-S3 dev board). Other chips cannot run Droidputer apps."
    const val ALLOW_USB = "Tap Allow when Android asks for USB access. If no dialog appears, unplug and replug the board."

    /** A verified flash, then no boot / HELLO from the board within the observation window. */
    fun noBootAfterFlash(): List<String> = listOf(RST, NATIVE_PORT, DATA_CABLE, OTG, BOOT_REPLUG)

    /** A flash that failed; [kind] is [EspFlashException.kind]. */
    fun flashFailed(kind: String?): List<String> = when (kind) {
        "no_permission" -> listOf(ALLOW_USB, DATA_CABLE, OTG)
        "unsupported_chip" -> listOf(ESP32_S3)
        "no_board" -> listOf(NATIVE_PORT, DATA_CABLE, OTG, BOOT_REPLUG, ESP32_S3)
        else -> listOf(RST, NATIVE_PORT, DATA_CABLE, OTG, BOOT_REPLUG)
    }
}
