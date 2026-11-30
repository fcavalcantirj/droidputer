package com.droidputter.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import com.droidputter.core.link.LinkAction
import com.droidputter.core.link.LinkEvent
import com.droidputter.core.link.LinkState
import com.droidputter.core.link.LinkStateMachine
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.ProbeTable
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialProber

private const val ACTION_USB_PERMISSION = "com.droidputter.USB_PERMISSION"
private const val ESP_VENDOR_ID = 0x303A
private const val ESP_PRODUCT_ID = 0x1001

/** Everything the connection screen needs to render, in one immutable snapshot. */
data class LinkStatus(
    val state: LinkState,
    val deviceName: String?,
    val permissionGranted: Boolean?,
    val missedPings: Int,
    val availableDevices: List<String>,
    /** The last failure to open the ESP's port ("... (retry 2/3)"), null once a port opened. */
    val lastError: String? = null,
)

/**
 * Owns the USB attach/permission/open dance and drives [LinkStateMachine] with the result:
 * device plugged in -> [LinkEvent.DeviceAttached] (permission requested as its side effect),
 * permission dialog answered -> [LinkEvent.PermissionGranted]/[LinkEvent.PermissionDenied],
 * port opened -> [LinkEvent.Opened], unplugged (including an ESP-side reset, which
 * re-enumerates the same VID/PID and re-triggers the attach intent) -> [LinkEvent.Detached].
 * Actions returned by the state machine that this class does not itself cause (SEND_HELLO_ACK,
 * SEND_PING) are forwarded to [onAction] for the caller to execute. Every state/device/permission
 * change is mirrored into [onStatus] so a connection screen can render without polling.
 */
class UsbLinkManager(
    private val context: Context,
    private val stateMachine: LinkStateMachine,
    private val onTransportOpened: (UsbDpTransport) -> Unit,
    private val onTransportClosed: () -> Unit,
    private val onAction: (LinkAction) -> Unit = {},
    private val onStatus: (LinkStatus) -> Unit = {},
) {
    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val prober = UsbSerialProber(
        ProbeTable().apply { addProduct(ESP_VENDOR_ID, ESP_PRODUCT_ID, CdcAcmSerialDriver::class.java) },
    )
    private val defaultProber = UsbSerialProber.getDefaultProber()

    private var transport: UsbDpTransport? = null
    private var started = false
    private var deviceName: String? = null
    private var permissionGranted: Boolean? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var openFailures = 0
    private var lastError: String? = null

    /** A raw USB session (the phone-side flasher) owns the device: the link path stands down and
     *  every attach / permission result is handed to the client as an opened connection instead. */
    interface RawDeviceClient {
        fun onDeviceReady(driver: UsbSerialDriver, connection: UsbDeviceConnection)
    }
    @Volatile private var rawClient: RawDeviceClient? = null   // set by the flasher on Dispatchers.IO, read on main

    fun beginRawSession(client: RawDeviceClient) {
        rawClient = client
        dispatch(LinkEvent.Detached)   // LINKED -> RECONNECTING so the later DeviceAttached is accepted
        closeTransport()
        emitStatus()
    }

    /** Back to normal: re-probe the device (the freshly flashed app is enumerating) and relink. */
    fun endRawSession() {
        rawClient = null
        reconnect()
    }

    fun openDevice(device: UsbDevice): UsbDeviceConnection? = usbManager.openDevice(device)

    fun hasPermission(device: UsbDevice): Boolean = usbManager.hasPermission(device)

    /** Asks Android for the device; a grant reaches the raw client through [handOverRaw]. */
    fun requestRawPermission(device: UsbDevice) = requestPermission(device)

    private fun handOverRaw(client: RawDeviceClient, device: UsbDevice?) {
        val driver = (device?.let { prober.probeDevice(it) ?: defaultProber.probeDevice(it) }) ?: findDevice() ?: return
        if (!usbManager.hasPermission(driver.device)) { requestPermission(driver.device); return }
        val connection = usbManager.openDevice(driver.device) ?: return
        client.onDeviceReady(driver, connection)
    }

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val device = intent.getParcelableExtraCompat<UsbDevice>(UsbManager.EXTRA_DEVICE)
            permissionGranted = granted
            rawClient?.let { raw -> if (granted) handOverRaw(raw, device); emitStatus(); return }
            dispatch(if (granted) LinkEvent.PermissionGranted else LinkEvent.PermissionDenied)
            if (granted && device != null) open(device)
            emitStatus()
        }
    }

    private val attachReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> rawClient?.let { raw -> handOverRaw(raw, null); emitStatus(); return } ?: findDevice()?.let {
                    // Drive the state machine too. Without DeviceAttached a re-plug after a physical
                    // detach stays in RECONNECTING: PermissionGranted is ignored (needs
                    // PERMISSION_PENDING), the port still opens, and the ESP's HELLO is ignored
                    // (needs OPENING) -- linked-looking port, HELLO_ACK never sent, tee never on
                    // (2026-09-03 13:35 [REAL], Pense-Bem back from the Mac; only force-stop relinked).
                    dispatch(LinkEvent.DeviceAttached)
                    requestPermission(it.device)
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (rawClient != null) return   // the flasher expects the reset's re-enumeration
                    dispatch(LinkEvent.Detached)
                    closeTransport()
                }
            }
            emitStatus()
        }
    }

    /** Registers receivers and, if the ESP is already plugged in, kicks off permission/open. */
    fun start() {
        if (started) return
        started = true
        ContextCompat.registerReceiver(
            context,
            permissionReceiver,
            IntentFilter(ACTION_USB_PERMISSION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        val attachFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(context, attachReceiver, attachFilter, ContextCompat.RECEIVER_NOT_EXPORTED)

        findDevice()?.let { driver ->
            dispatch(LinkEvent.DeviceAttached)
            requestPermission(driver.device)
        }
        emitStatus()
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { context.unregisterReceiver(permissionReceiver) }
        runCatching { context.unregisterReceiver(attachReceiver) }
        handler.removeCallbacksAndMessages(null)
        closeTransport()
    }

    /** Manual "Reconnect" action: re-probes for the ESP and, if present, re-requests permission
     * even from [LinkState.ERROR] or [LinkState.RECONNECTING] where no OS intent will retry it
     * on its own (e.g. permission was denied once, or the state machine gave up after missed
     * pings but the device never physically detached). No-op if nothing is plugged in, and while the
     * flasher holds the port: the reader's catch calls this 1.5 s after the flasher closed the link, and
     * the permission answer re-opened the device mid-flash (3 of 13 phone flashes, 2026-10-10 [REAL]);
     * [endRawSession] re-probes once the flash is done. */
    fun reconnect() {
        if (rawClient != null) { android.util.Log.d("Droidputter", "reconnect skipped: the flasher holds the port"); return }
        runCatching {
            findDevice()?.let { driver ->
                dispatch(LinkEvent.DeviceAttached)
                requestPermission(driver.device)
            }
            emitStatus()
        }.onFailure { android.util.Log.w("Droidputter", "reconnect failed: ${it.message}") }
    }

    fun findDevice(): UsbSerialDriver? =
        usbManager.deviceList.values.firstNotNullOfOrNull { device ->
            prober.probeDevice(device) ?: defaultProber.probeDevice(device)
        }

    private fun requestPermission(device: UsbDevice) {
        // Android 14+ (targetSdk 34+) rejects FLAG_MUTABLE on an implicit intent; making the
        // intent explicit (setPackage) is what allows the system to still fill in
        // EXTRA_PERMISSION_GRANTED/EXTRA_DEVICE when it delivers the permission result.
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val flags = PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val pendingIntent = PendingIntent.getBroadcast(context, 0, intent, flags)
        // The board can vanish between the attach broadcast and this call (re-enumeration, a loose cable); UsbService
        // then throws IllegalArgumentException across the binder. Play vitals 2026-11-12: Pixel 9 Pro XL, API 37,
        // crash from the attach receiver. Ask only for a device that is still attached, and never crash on the answer.
        if (usbManager.deviceList.values.none { it.deviceName == device.deviceName }) {
            lastError = "the board left USB before Android could ask for access -- replug it or tap Reconnect"
            return
        }
        try {
            usbManager.requestPermission(device, pendingIntent)
        } catch (e: IllegalArgumentException) {
            permissionRequestFailed(e)
        } catch (e: SecurityException) {
            permissionRequestFailed(e)
        }
    }

    private fun permissionRequestFailed(e: RuntimeException) {
        android.util.Log.w("Droidputter", "usb permission request failed: ${e.message}")
        com.droidputter.telemetry.Telemetry.exception(e, mapOf("where" to "usb_permission"))
        lastError = "Android refused the USB access request -- replug the board or tap Reconnect"
    }

    private fun open(device: UsbDevice) {
        val driver = prober.probeDevice(device) ?: defaultProber.probeDevice(device) ?: return
        val connection = usbManager.openDevice(driver.device) ?: return
        val opened = try {
            UsbDpTransport(driver.ports[0], connection)
        } catch (e: java.io.IOException) {
            runCatching { connection.close() }
            openFailed(e)
            return
        }
        openFailures = 0
        lastError = null
        transport = opened
        deviceName = device.productName ?: device.deviceName
        dispatch(LinkEvent.Opened)
        onTransportOpened(opened)
        emitStatus()
    }

    /**
     * Opening the port failed (v0.0.6 crashed here). Bounded retries with backoff, each one re-probing because the
     * ESP may have re-enumerated as a new UsbDevice; after the last one, wait for the next attach intent or a
     * manual Reconnect. Reported once per failure streak as a non-fatal, never as a crash.
     */
    private fun openFailed(e: java.io.IOException) {
        openFailures++
        val msg = e.message ?: e.javaClass.simpleName
        android.util.Log.w("Droidputter", "usb open failed ($openFailures/${OPEN_RETRY_MS.size}): $msg")
        if (openFailures == 1) com.droidputter.telemetry.Telemetry.exception(e, mapOf("where" to "usb_open"))
        if (openFailures <= OPEN_RETRY_MS.size) {
            lastError = "could not open the ESP's USB port: $msg (retry $openFailures/${OPEN_RETRY_MS.size})"
            handler.postDelayed({
                if (started && transport == null && rawClient == null) {
                    findDevice()?.device?.takeIf { usbManager.hasPermission(it) }?.let { open(it) }
                }
            }, OPEN_RETRY_MS[openFailures - 1])
        } else {
            lastError = "could not open the ESP's USB port: $msg -- replug it or tap Reconnect"
            openFailures = 0
        }
        emitStatus()
    }

    private fun closeTransport() {
        transport?.close()
        transport = null
        deviceName = null
        onTransportClosed()
    }

    /** The activity decodes frames; a HELLO means the ESP is up on this link. Routed through here so
     *  the published [LinkStatus] follows the state machine (OPENING -> LINKED), which is what
     *  starts the foreground service that keeps the USB link alive through screen-off/Doze. */
    fun onHelloReceived() {
        dispatch(LinkEvent.HelloReceived)
        emitStatus()
    }

    /** The reader thread died with an IOException (device gone or re-enumerating). Same handling as
     *  a physical detach: close the port and wait for the OS attach intent to bring it back. Not while the
     *  flasher holds the port: [beginRawSession] closed the link on purpose and already moved the state. */
    fun onReaderFailed() {
        if (rawClient != null) { android.util.Log.d("Droidputter", "reader failure ignored: the flasher closed the link"); return }
        dispatch(LinkEvent.Detached)
        closeTransport()
        emitStatus()
    }

    private fun dispatch(event: LinkEvent) {
        stateMachine.handle(event).forEach(onAction)
    }

    private fun emitStatus() {
        val devices = usbManager.deviceList.values.map { it.productName ?: it.deviceName }
        onStatus(LinkStatus(stateMachine.state, deviceName, permissionGranted, stateMachine.missedPings, devices, lastError))
    }
}

private inline fun <reified T> Intent.getParcelableExtraCompat(name: String): T? =
    @Suppress("DEPRECATION")
    getParcelableExtra(name)

/** Backoff before each retry of a failed port open (UsbLinkManager.openFailed). */
private val OPEN_RETRY_MS = longArrayOf(500, 1_000, 2_000)
