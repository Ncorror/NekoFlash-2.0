package ru.forum.adbfastboottool

import android.hardware.usb.*
import android.annotation.SuppressLint
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.ArrayDeque
import java.util.concurrent.CancellationException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong

private const val EXPECTED_REBOOT_DISCONNECT_WINDOW_NS = 15_000_000_000L

/**
 * ADB protocol для одной USB Host или Wireless debugging transport-сессии.
 *
 * Класс владеет ADB authentication, single-reader dispatcher, shell/sync и sideload.
 * Экземпляр одноразовый: после transport failure или [disconnect] его нельзя переиспользовать.
 * Команды отправляются напрямую transport-слою; disconnect считается успешным только
 * для протокольно односторонних сервисов (например reboot), где это явно ожидается.
 */
class AdbProtocol private constructor(
    private val usbManager: UsbManager?,
    private val device: UsbDevice?,
    private val adbKeyStore: AdbKeyStore,
    private val onLog: (String) -> Unit,
    private val onProgress: (Int, String) -> Unit,
    private val preferredInterfaceIndex: Int?,
    private val rawShellLogsDir: File,
    private val wirelessTransport: AdbWirelessTransport?
) {
    constructor(
        usbManager: UsbManager,
        device: UsbDevice,
        keyDirectory: File,
        onLog: (String) -> Unit,
        onProgress: (Int, String) -> Unit = { _, _ -> },
        preferredInterfaceIndex: Int? = null,
        rawShellLogsDir: File = File(keyDirectory.parentFile ?: keyDirectory, "diagnostics/adb-shell")
    ) : this(
        usbManager, device, AdbKeyStore(keyDirectory, onLog), onLog,
        onProgress, preferredInterfaceIndex, rawShellLogsDir, null
    )

    constructor(
        keyStore: AdbKeyStore,
        host: String,
        port: Int,
        onLog: (String) -> Unit,
        onProgress: (Int, String) -> Unit = { _, _ -> },
        rawShellLogsDir: File
    ) : this(null, null, keyStore, onLog, onProgress, null, rawShellLogsDir, AdbWirelessTransport(host, port))

    // This is a *target-device* ADB shell path, not an Android host path.
    // Environment.getExternalStorageDirectory() would refer to the wrong phone.
    @SuppressLint("SdCardPath")
    private fun remoteObbDirectory(packageName: String): String =
        "/sdcard/Android/obb/$packageName"

    private val LOCAL_ADB_VERSION = if (wirelessTransport == null) AdbPacketChecksum.VERSION_WITH_CHECKSUM
        else AdbPacketChecksum.VERSION_SKIP_CHECKSUM

    private var connection: UsbDeviceConnection? = null
    private var endpointIn: UsbEndpoint? = null
    private var endpointOut: UsbEndpoint? = null
    private var adbInterface: UsbInterface? = null
    @Volatile private var wirelessReady = false

    /** Application-owned protocol evidence, never bytes printed by an executed command. */
    @Volatile internal var onDiagnostic: (String) -> Unit = onLog

    /** A logical ADB stream can fail while the physical session is still healthy. */
    internal enum class StreamIssue { NO_ACK, PEER_CLOSED, READ_TIMEOUT }

    internal data class OperationOutcome(
        val success: Boolean,
        val transportFailure: AdbPacketDispatcher.FailureCode?,
        val completedSources: Int? = null,
        val totalSources: Int? = null,
        val publicationUnconfirmed: Boolean = false,
        val streamIssue: StreamIssue? = null
    )

    private class OperationReceipt {
        var failure: AdbPacketDispatcher.FailureCode? = null
        var completed: Int? = null
        var total: Int? = null
        var publicationUnconfirmed = false
        var streamIssue: StreamIssue? = null
    }
    private val operationReceipt = ThreadLocal<OperationReceipt>()
    private class WireFailure(val kind: AdbPacketDispatcher.FailureCode?, message: String, cause: Throwable? = null) :
        IOException(message, cause)

    // Protocol operations run synchronously on one admitted worker. A reader callback,
    // a later operation and best-effort cleanup cannot assign a failure to this receipt.
    internal fun observeOperation(block: () -> Boolean): OperationOutcome {
        val prior = operationReceipt.get()
        val receipt = OperationReceipt()
        operationReceipt.set(receipt)
        try {
            val success = try {
                block()
            } catch (e: WireFailure) {
                recordWireFailure(e)
                false
            } catch (e: AdbTransferGate.Interrupted) {
                if (!noteReaderFailure()) throw e
                false
            }
            return OperationOutcome(success, receipt.failure.takeUnless { success }, receipt.completed, receipt.total,
                receipt.publicationUnconfirmed, receipt.streamIssue.takeUnless { success || receipt.failure != null })
        } finally {
            if (prior == null) operationReceipt.remove() else operationReceipt.set(prior)
        }
    }

    private inline fun <T> withoutReceipt(block: () -> T): T {
        val prior = operationReceipt.get() ?: return block()
        operationReceipt.remove()
        return try { block() } finally { operationReceipt.set(prior) }
    }

    internal val transportFailureCode: AdbPacketDispatcher.FailureCode?
        get() = (packetDispatcher?.failureCode ?: lastDispatcherSnapshot?.lastFailureCode)
            ?.takeUnless { it == AdbPacketDispatcher.FailureCode.NONE }

    private fun noteReaderFailure(): Boolean {
        val kind = transportFailureCode ?: return false
        if (stoppedByUser || shuttingDown) return false
        operationReceipt.get()?.failure = kind
        return true
    }

    /** A fully decoded shell/v2 EXIT precedes the final stream CLSE. A later
     * independent socket EOF must not erase the exit receipt. Neither truncation,
     * a protocol fault nor a user stop becomes a successful command this way. */
    private fun confirmedShellSuccess(exitCode: Int?): Boolean {
        val lostAfterExit = !stoppedByUser && !shuttingDown && exitCode != null &&
            when (transportFailureCode) {
                AdbPacketDispatcher.FailureCode.DEVICE_DISCONNECTED, AdbPacketDispatcher.FailureCode.USB_IN_FAILED -> true
                else -> false
            }
        return ShellV2EarlyClosePolicy.succeeded(exitCode, cancelled && !lostAfterExit)
    }

    private fun noteStreamIssue(issue: StreamIssue) {
        if (!stoppedByUser && !shuttingDown && !Thread.currentThread().isInterrupted && !noteReaderFailure()) {
            operationReceipt.get()?.streamIssue = issue
        }
    }

    private fun recordWireFailure(error: WireFailure) {
        if (!stoppedByUser && !shuttingDown) operationReceipt.get()?.failure = error.kind ?: transportFailureCode
        onDiagnostic(error.stackTraceToString())
    }

    internal fun ensureTransferConnected() {
        if (!isConnected || transportFailureCode != null) {
            throw WireFailure(transportFailureCode, "ADB transport disconnected")
        }
    }

    private fun operationError(detail: String, error: Exception) {
        if (error is WireFailure) {
            recordWireFailure(error)
            onDiagnostic(detail)
        } else if (error is AdbTransferIntegrity.SyncWriteFailed) {
            noteReaderFailure()
            onDiagnostic("$detail\n${error.stackTraceToString()}")
        } else {
            // A coincident disconnect is not proof that local I/O, evidence storage,
            // source validation or a peer's explicit rejection failed because of it.
            operationReceipt.get()?.streamIssue = null
            onDiagnostic(error.stackTraceToString())
            onLog(detail)
        }
    }

    @Volatile private var stoppedByUser = false
    @Volatile private var shuttingDown = false
    private val transferGate = AdbTransferGate()
    @Volatile private var activePullProbe: AdbPullProbe? = null
    private var cancelled: Boolean
        get() = transferGate.cancelled
        set(value) {
            synchronized(transferGate) {
                if (!value) stoppedByUser = false
                transferGate.cancelled = value
            }
        }
    @Volatile private var nextLocalId = 2
    // Local IDs >= 2 are monotonic within this transport. Late packets for
    // an operation retired by Ctrl+C must never reach *any* following service.
    @Volatile private var cancelledThroughLocalId = 1
    // Normally the stream owner sends CLSE in finally. Only an OPEN that lost
    // its acknowledgement to cancellation needs a deferred close on the next read.
    private val openWithoutRemoteId = linkedSetOf<Int>()
    @Volatile internal var onTransferProgress: ((AdbTransferProgress) -> Unit)? = null
    private fun transferProgress(operation: String, phase: String, bytes: Long, total: Long?) {
        onTransferProgress?.invoke(AdbTransferProgress(operation, phase, bytes, total))
    }
    private val deviceFeatures = linkedSetOf<String>()
    private var remoteBanner: String = ""
    private var peerProtocolVersion: Int = LOCAL_ADB_VERSION
    // Device-advertised CNXN maxdata, not the host's own inbound maximum.
    private var peerMaxPayloadSize: Int = AdbInteractiveInputChunkPolicy.FALLBACK_MAX_PAYLOAD
    private var pendingInboundChecksum: Int? = null
    private var pendingInboundLength: Int = 0
    private var pendingInboundCommand: Long = 0L
    private val adbWriteLock = Any()
    @Volatile private var packetDispatcher: AdbPacketDispatcher? = null
    @Volatile private var dispatchedPayloadPacket: AdbPacketDispatcher.Packet? = null
    private val dispatcherGeneration = AtomicLong(0L)
    @Volatile private var dispatcherTransportFailed = false
    @Volatile private var lastDispatcherSnapshot: AdbPacketDispatcher.Snapshot? = null
    @Volatile private var directReadFailureCode: AdbPacketDispatcher.FailureCode? = null
    @Volatile private var directReadFailureMessage: String? = null
    var onTransportFailure: ((AdbPacketDispatcher.FailureCode, String) -> Unit)? = null
    internal var onExpectedRebootDisconnect: (() -> Unit)? = null
    private var captureReadDeadlineNs: Long? = null

    // ADB reboot is a one-way service: the device may disconnect before
    // sending A_OKAY/A_CLSE or just after acknowledging the service.
    private val rebootOpenLock = Any()
    private var expectedRebootDisconnectUntilNs: Long? = null

    private val interactiveShellLock = Any()
    private var interactiveShellSession: InteractiveShellSession? = null
    var onInteractiveChanged: ((Boolean) -> Unit)? = null
    var onPtyPreview: ((String, Int) -> Unit)? = null

    val isConnected: Boolean
        get() = !shuttingDown && !dispatcherTransportFailed && transportFailureCode == null && (wirelessReady ||
            (connection != null && endpointIn != null && endpointOut != null && adbInterface != null))

    val isWireless: Boolean get() = wirelessTransport != null
    internal val wirelessDialTransient: Boolean get() = wirelessTransport?.dialTransient == true

    private val A_CNXN = 0x4E584E43L
    private val A_OPEN = 0x4E45504FL
    private val A_OKAY = 0x59414B4FL
    private val A_CLSE = 0x45534C43L
    private val A_WRTE = 0x45545257L
    private val A_AUTH = 0x48545541L
    private val A_STLS = 0x534C5453L
    private val A_STLS_VERSION = 0x01000000

    private val AUTH_TOKEN        = 1
    private val AUTH_SIGNATURE    = 2
    private val AUTH_RSAPUBLICKEY = 3

    private val SIDELOAD_BLOCK_SIZE = 65536
    private val MAX_PAYLOAD = 1048576
    private val SYNC_DATA_CHUNK = 64 * 1024
    private val USB_BULK_CHUNK_BYTES = 16 * 1024
    private val SYNC_MAX_STRING = 1024 * 1024
    private val SYNC_MODE_IFMT = 61440       // 0170000
    private val SYNC_MODE_IFDIR = 16384      // 0040000
    private val SYNC_MODE_IFREG = 32768      // 0100000
    private val SYNC_MODE_IFLNK = 40960      // 0120000

    private val SHELL_ID_STDIN = 0
    private val SHELL_ID_STDOUT = 1
    private val SHELL_ID_STDERR = 2
    private val SHELL_ID_EXIT = 3
    private val SHELL_ID_CLOSE_STDIN = 4
    private val SHELL_ID_WINDOW_SIZE = 5
    private val SHELL_PACKET_HEADER = 5

    private val EMPTY_PAYLOAD = ByteArray(0)
    private val outboundHeaderBuffer = ByteArray(24)
    private val inboundHeaderBuffer = ByteArray(24)

    private val MAX_RECOVERY_INSTALL_LOG_CHARS = 512 * 1024
    private val SIDELOAD_CLOSE_VERIFY_PENDING_PERCENT = 95


    private fun clearPendingInboundPayload() {
        pendingInboundChecksum = null
        pendingInboundLength = 0
        pendingInboundCommand = 0L
    }

    enum class PeerMode { DEVICE, RECOVERY, SIDELOAD, UNKNOWN }

    /** Host-side stdout redirect of a one-shot shell command: `adb logcat > file`. */
    data class ShellRedirect(val target: File, val append: Boolean)

    enum class SideloadFailureKind { FILE, TRANSPORT, PROTOCOL }

    sealed class SideloadResult {
        object TransferComplete : SideloadResult()
        data class TransferClosedBeforeDoneDone(
            val servedBytes: Long,
            val totalBytes: Long,
            val percent: Int,
            val message: String
        ) : SideloadResult()
        object Cancelled : SideloadResult()
        data class NotInSideloadMode(val mode: PeerMode) : SideloadResult()
        data class Failed(val kind: SideloadFailureKind, val message: String) : SideloadResult()
    }

    data class DeviceDiagnostics(
        val remoteBanner: String,
        val peerMode: PeerMode,
        val features: List<String>,
        val supportsShellV2: Boolean,
        val interactiveShellActive: Boolean,
        val publicKeyPath: String,
        val dispatcherRunning: Boolean = false,
        val queuedPackets: Int = 0,
        val packetsRead: Long = 0L,
        val readerTimeouts: Long = 0L,
        val readerFailures: Long = 0L,
        val lastReaderFailureCode: String = AdbPacketDispatcher.FailureCode.NONE.name,
        val lastReaderFailureMessage: String? = null
    )

    val supportsShellV2: Boolean
        get() = deviceFeatures.contains("shell_v2")

    val peerMode: PeerMode
        get() = when {
            remoteBanner.startsWith("sideload::", ignoreCase = true) -> PeerMode.SIDELOAD
            remoteBanner.startsWith("recovery::", ignoreCase = true) -> PeerMode.RECOVERY
            remoteBanner.startsWith("device::", ignoreCase = true) -> PeerMode.DEVICE
            else -> PeerMode.UNKNOWN
        }

    val interactiveIdentity: Any?
        get() = synchronized(interactiveShellLock) { interactiveShellSession }

    val hasInteractiveShell: Boolean
        get() = synchronized(interactiveShellLock) { interactiveShellSession != null }

    fun currentDiagnostics(): DeviceDiagnostics {
        val dispatcher = packetDispatcher?.snapshot() ?: lastDispatcherSnapshot
        return DeviceDiagnostics(
            remoteBanner = remoteBanner,
            peerMode = peerMode,
            features = deviceFeatures.toList(),
            supportsShellV2 = supportsShellV2,
            interactiveShellActive = hasInteractiveShell,
            publicKeyPath = adbKeyStore.publicKeyPath(),
            dispatcherRunning = dispatcher?.running == true,
            queuedPackets = dispatcher?.queuedPackets ?: 0,
            packetsRead = dispatcher?.packetsRead ?: 0L,
            readerTimeouts = dispatcher?.readTimeouts ?: 0L,
            readerFailures = dispatcher?.readFailures ?: 0L,
            lastReaderFailureCode = dispatcher?.lastFailureCode?.name ?: AdbPacketDispatcher.FailureCode.NONE.name,
            lastReaderFailureMessage = dispatcher?.lastFailureMessage
        )
    }

    // ─── ПОДКЛЮЧЕНИЕ ─────────────────────────────────────────────────────────

    fun connect(): Boolean {
        shuttingDown = false
        cancelled = false
        dispatcherTransportFailed = false
        lastDispatcherSnapshot = null
        directReadFailureCode = null
        directReadFailureMessage = null
        peerProtocolVersion = LOCAL_ADB_VERSION
        clearPendingInboundPayload()

        wirelessTransport?.let { return connectWireless(it) }
        val usbManager = requireNotNull(usbManager)
        val device = requireNotNull(device)
        val iface = findAdbInterface(device) ?: run {
            onLog("ERROR: ADB interface not found")
            return false
        }
        adbInterface = iface

        val endpoints = findBulkEndpoints(iface)
        endpointIn = endpoints.first
        endpointOut = endpoints.second
        if (endpointIn == null || endpointOut == null) {
            onLog("ERROR: ADB bulk endpoints not found")
            disconnect()
            return false
        }

        onLog(
            "ADB USB transport: interface=${iface.id}, " +
                "IN=0x${endpointIn!!.address.toString(16)}, " +
                "OUT=0x${endpointOut!!.address.toString(16)}"
        )

        connection = usbManager.openDevice(device)
        if (connection == null) {
            onLog("ERROR: Could not open USB device for ADB")
            disconnect()
            return false
        }
        if (!connection!!.claimInterface(iface, true)) {
            onLog("ERROR: Could not claim ADB interface")
            disconnect()
            return false
        }

        // Один transport, одно CNXN-рукопожатие. Автоматическое close/reopen и
        // повторный CNXN здесь запрещены: на ряде Android USB host это вызывало
        // detach/attach цикл и разрушало нормальную AUTH-последовательность.
        return try {
            sendMessageInternal(
                A_CNXN,
                LOCAL_ADB_VERSION,
                MAX_PAYLOAD,
                "host::NekoFlash\u0000".toByteArray(Charsets.UTF_8)
            )

            val header = readHeader() ?: run {
                onLog("ERROR: ADB connection failed (no response)")
                disconnect()
                return false
            }

            when (header.command) {
                A_CNXN -> {
                    handleConnectionBanner(header)
                    onLog("=== ADB CONNECTION ESTABLISHED ===")
                    startPacketDispatcher()
                    true
                }

                A_AUTH -> {
                    val ok = handleAuthPacket(header)
                    if (!ok) disconnect() else startPacketDispatcher()
                    ok
                }

                else -> {
                    if (header.dataLength > 0) readData(header.dataLength)
                    onLog("ERROR: Unexpected ADB response (cmd=0x${header.command.toString(16)})")
                    disconnect()
                    false
                }
            }
        } catch (e: Exception) {
            onLog("ERROR: ADB connection failed: ${e.message ?: e.javaClass.simpleName}")
            disconnect()
            false
        }
    }

    private fun connectWireless(transport: AdbWirelessTransport): Boolean = try {
        transport.connect()
        sendMessageInternal(A_CNXN, LOCAL_ADB_VERSION, MAX_PAYLOAD, "host::NekoFlash\u0000".toByteArray(Charsets.UTF_8))
        val stls = readHeaderDirect()
        if (stls?.command != A_STLS || stls.arg0 != A_STLS_VERSION || stls.dataLength != 0) {
            throw IOException("Expected Wireless debugging TLS upgrade on the connection port")
        }
        sendMessageInternal(A_STLS, A_STLS_VERSION, 0, EMPTY_PAYLOAD)
        transport.upgradeToTls(adbKeyStore)
        val banner = readHeaderDirect()
        if (banner?.command != A_CNXN) throw IOException("No ADB connection confirmation after TLS")
        handleConnectionBanner(banner)
        transport.finishHandshake()
        wirelessReady = true
        onLog("=== ADB WIRELESS CONNECTION ESTABLISHED ===")
        startPacketDispatcher()
        true
    } catch (error: Exception) {
        onLog("ERROR: ADB Wireless debugging connection failed: ${error.message ?: error.javaClass.simpleName}")
        disconnect()
        false
    }

    private fun findAdbInterface(device: UsbDevice): UsbInterface? {
        preferredInterfaceIndex?.let { index ->
            if (index in 0 until device.interfaceCount) {
                val iface = device.getInterface(index)
                if (isAdbInterface(iface) && findBulkEndpoints(iface).let { it.first != null && it.second != null }) {
                    return iface
                }
                onLog("⚠️ Selected ADB interface=$index no longer matches the expected descriptor — running a safe search")
            }
        }

        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (isAdbInterface(iface) && findBulkEndpoints(iface).let { it.first != null && it.second != null }) {
                return iface
            }
        }
        return null
    }

    private fun isAdbInterface(iface: UsbInterface): Boolean =
        iface.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC &&
            iface.interfaceSubclass == 0x42 &&
            iface.interfaceProtocol == 0x01

    private fun findBulkEndpoints(iface: UsbInterface): Pair<UsbEndpoint?, UsbEndpoint?> {
        var input: UsbEndpoint? = null
        var output: UsbEndpoint? = null
        for (i in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(i)
            if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            if (ep.direction == UsbConstants.USB_DIR_IN && input == null) input = ep
            if (ep.direction == UsbConstants.USB_DIR_OUT && output == null) output = ep
        }
        return input to output
    }

    private fun handleAuthPacket(firstHeader: AdbHeader): Boolean {
        if (firstHeader.arg0 != AUTH_TOKEN) {
            if (firstHeader.dataLength > 0) readData(firstHeader.dataLength)
            onLog("❌ Unsupported ADB AUTH type: ${firstHeader.arg0}")
            return false
        }

        val firstToken = readData(firstHeader.dataLength) ?: run {
            onLog("❌ Could not read ADB AUTH TOKEN")
            return false
        }

        onLog("🔐 ADB AUTH: device requires RSA authorization")

        var publicKeySent = false
        try {
            val signature = adbKeyStore.signToken(firstToken)
            onLog("🔑 Trying authorization with the saved ADB RSA key")
            sendMessageInternal(A_AUTH, AUTH_SIGNATURE, 0, signature)
        } catch (e: Exception) {
            onLog("⚠️ Could not sign ADB TOKEN: ${e.message ?: e.javaClass.simpleName}")
            publicKeySent = sendAdbPublicKeyForAuth()
            if (!publicKeySent) return false
        }

        repeat(12) { attempt ->
            if (cancelled) return false

            val timeout = if (publicKeySent) 60_000 else 10_000
            val header = readHeader(timeoutMs = timeout) ?: run {
                if (publicKeySent) {
                    onLog("❌ ADB RSA was not confirmed on the device within 60 seconds")
                } else {
                    onLog("❌ Device did not respond to the ADB RSA signature")
                }
                return false
            }

            when (header.command) {
                A_CNXN -> {
                    handleConnectionBanner(header)
                    onLog("✅ ADB authorized. Connection established.")
                    return true
                }

                A_AUTH -> {
                    when (header.arg0) {
                        AUTH_TOKEN -> {
                            if (header.dataLength > 0 && readData(header.dataLength) == null) {
                                onLog("❌ Could not read repeated ADB AUTH TOKEN")
                                return false
                            }

                            if (!publicKeySent) {
                                publicKeySent = sendAdbPublicKeyForAuth()
                                if (!publicKeySent) return false
                            } else if (attempt % 3 == 2) {
                                onLog("⏳ Still waiting for ADB RSA confirmation on the device...")
                            }
                        }

                        else -> {
                            if (header.dataLength > 0) readData(header.dataLength)
                            onLog("❌ Unsupported ADB AUTH type: ${header.arg0}")
                            return false
                        }
                    }
                }

                else -> {
                    if (header.dataLength > 0) readData(header.dataLength)
                    onLog("❌ Unexpected response during ADB AUTH: cmd=0x${header.command.toString(16)}")
                    return false
                }
            }
        }

        onLog("❌ ADB RSA authorization did not complete")
        onLog("💡 Check the device screen, USB debugging, and 'Always allow from this computer'")
        return false
    }


    private fun sendAdbPublicKeyForAuth(): Boolean {
        return try {
            val publicKeyPayload = adbKeyStore.publicKeyPayload()
            sendMessageInternal(A_AUTH, AUTH_RSAPUBLICKEY, 0, publicKeyPayload)
            onLog("📤 ADB public key sent")
            onLog("⏳ Confirm the 'Allow USB debugging' prompt on the device screen")
            onLog("ℹ️ Public key saved: ${adbKeyStore.publicKeyPath()}")
            true
        } catch (e: Exception) {
            onLog("❌ Could not send ADB public key: ${e.message ?: e.javaClass.simpleName}")
            false
        }

    }

    private fun handleConnectionBanner(header: AdbHeader) {
        peerProtocolVersion = header.arg0
        peerMaxPayloadSize = AdbInteractiveInputChunkPolicy.maxWirePayload(header.arg1, MAX_PAYLOAD)
        val bannerBytes = readData(header.dataLength)
        if (isWireless && bannerBytes == null) throw IOException("Invalid ADB connection banner after TLS")
        remoteBanner = bannerBytes?.toString(Charsets.UTF_8)?.trimEnd('\u0000').orEmpty()
        parseRemoteFeatures(remoteBanner)
        if (remoteBanner.isNotBlank()) onLog("ADB banner: $remoteBanner")
        if (supportsShellV2) {
            onLog("✅ ADB feature shell_v2 detected: exit code and stdout/stderr separation are available")
        } else {
            onLog("ℹ️ ADB feature shell_v2 is not advertised: shell will run in legacy mode without an exact exit code")
        }
    }

    private fun parseRemoteFeatures(banner: String) {
        deviceFeatures.clear()
        val featureText = banner.substringAfter("::")
            .split(';')
            .firstOrNull { it.startsWith("features=") }
            ?.substringAfter("features=")
            .orEmpty()
        if (featureText.isNotBlank()) {
            featureText.split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { deviceFeatures.add(it) }
        }
    }

    // ─── SIDELOAD ─────────────────────────────────────────────────────────────



    fun sideloadZip(file: File): SideloadResult = sideloadZip(FirmwareSource.WorkspaceFile(file))

    internal fun sideloadZip(
        source: FirmwareSource,
        resolver: android.content.ContentResolver? = null,
        validateOpened: ((FirmwareSource.Opened, () -> Boolean) -> Unit)? = null
    ): SideloadResult {
        if (!isConnected) {
            return SideloadResult.Failed(SideloadFailureKind.TRANSPORT, "No ADB connection")
        }
        if (peerMode != PeerMode.SIDELOAD) {
            onLog("ERROR: ADB Sideload is not started. Current ADB mode: ${peerMode.name}")
            onLog("💡 Open: Recovery → Apply update → Apply from ADB")
            return SideloadResult.NotInSideloadMode(peerMode)
        }

        // Set the operation boundary before a potentially slow SAF open, not after:
        // a Ctrl+C arriving while the provider opens must not be erased.
        cancelled = false
        // SAF permissions and seekability must be verified before USB writes.
        val opened = try {
            source.open(resolver)
        } catch (error: Exception) {
            return SideloadResult.Failed(
                SideloadFailureKind.FILE,
                "Cannot open seekable ZIP: ${error.message ?: error.javaClass.simpleName}. Use Import for providers without random-access files."
            )
        }
        val fileSize = opened.sizeBytes
        if (fileSize <= 0L) {
            opened.close()
            return SideloadResult.Failed(SideloadFailureKind.FILE, "ZIP is empty or has unknown length")
        }

        // A GUI-reviewed document can change between picker and transfer. Inspect this exact
        // open descriptor before the first A_OPEN; never reopen it after validation.
        if (validateOpened != null) {
            var validated = false
            try {
                validateOpened(opened) { cancelled }
                validated = true
            } catch (stop: CancellationException) {
                if (!cancelled) throw stop
                return if (isConnected) SideloadResult.Cancelled
                       else SideloadResult.Failed(SideloadFailureKind.TRANSPORT, "ADB transport disconnected during package validation")
            } finally {
                if (!validated) opened.close()
            }
        }
        if (cancelled) return opened.use {
            if (isConnected) SideloadResult.Cancelled
            else SideloadResult.Failed(SideloadFailureKind.TRANSPORT, "ADB transport disconnected before sideload OPEN")
        }
        onLog("Starting ADB Sideload: ${source.displayName} ($fileSize bytes)")
        onProgress(0, "ADB Sideload · waiting for recovery requests")

        val generation = dispatcherGeneration.get()
        val dispatcher = packetDispatcher
            ?: return opened.use { SideloadResult.Failed(SideloadFailureKind.TRANSPORT, "ADB reader unavailable") }
        val localId = allocateStreamId() ?: return opened.use {
            when {
                !isConnected -> SideloadResult.Failed(SideloadFailureKind.TRANSPORT, "ADB transport disconnected before sideload OPEN")
                cancelled -> SideloadResult.Cancelled
                else -> SideloadResult.Failed(SideloadFailureKind.PROTOCOL, "No safe ADB stream ID available; reconnect")
            }
        }
        var remoteId = 0
        var openSent = false
        var openResolved = false
        fun lost() = dispatcherGeneration.get() != generation || !isConnected || !dispatcher.snapshot().running
        fun readSession(slice: Int) = takeSessionPacket(dispatcher, slice,
            allowRetired = { packet -> packet.arg1 == localId && lost() },
            stopWaiting = { cancelled && !lost() })
        val sessionStartedNs = System.nanoTime()
        fun next(phase: SideloadPacketWait.Phase) = SideloadPacketWait.await(
            phase, { cancelled }, ::lost, sessionStartNs = sessionStartedNs
        ) { slice ->
            var packet = readSession(slice)
            // Discard late responses from a prior stream without extending our deadline.
            // Drain stale packets already queued ahead of the terminal receipt on EOF.
            while (packet != null && (packet.arg1 != localId ||
                    (remoteId != 0 && packet.arg0 != remoteId && !(packet.command == A_CLSE && packet.arg0 == 0)))) {
                if (!lost()) return@await null
                packet = readSession(0)
            }
            packet
        }
        var servedBytes = 0L
        fun transportClosed(message: String, kind: SideloadFailureKind = SideloadFailureKind.TRANSPORT): SideloadResult {
            val percent = ((servedBytes * 100L) / fileSize).toInt().coerceIn(0, 100)
            return if (percent >= SIDELOAD_CLOSE_VERIFY_PENDING_PERCENT) {
                val detail = "$message after ≈$percent% transfer. Check the final result on the Recovery screen."
                onProgress(100, "ADB Sideload · waiting for Recovery verification")
                onLog("⚠️ ADB Sideload: $detail")
                SideloadResult.TransferClosedBeforeDoneDone(servedBytes, fileSize, percent, detail)
            } else {
                onLog("❌ ADB Sideload: $message")
                SideloadResult.Failed(kind, message)
            }
        }

        return opened.use { reader ->
          try {
            sendMessageInternal(A_OPEN, localId, 0,
                "sideload-host:${fileSize}:$SIDELOAD_BLOCK_SIZE\u0000".toByteArray())
            openSent = true
            val openResp = next(SideloadPacketWait.Phase.OPEN)
            openResolved = openResp.command == A_CLSE || (openResp.command == A_OKAY && openResp.arg0 > 0)
            if (openResp.command != A_OKAY || openResp.arg0 <= 0) {
                return SideloadResult.Failed(SideloadFailureKind.PROTOCOL, "Recovery did not confirm sideload-host OPEN")
            }
            remoteId = openResp.arg0
            val coverage = SideloadCoverage(fileSize, SIDELOAD_BLOCK_SIZE)
            var lastLoggedBucket = -1
            var result: SideloadResult? = null

            fun fail(kind: SideloadFailureKind, message: String): SideloadResult.Failed {
                onLog("❌ ADB Sideload: $message")
                return SideloadResult.Failed(kind, message)
            }

            // Recovery's FUSE block remains 64 KiB. Only ADB framing is fragmented:
            // a block is not acknowledged in coverage until every WRTE has its ACK.
            val pendingRequests = ArrayDeque<AdbPacketDispatcher.Packet>()
            fun sendBlock(bytes: ByteArray): SideloadResult? {
                var offset = 0
                do {
                    if (cancelled && !lost()) throw CancellationException("Sideload cancelled")
                    val end = minOf(bytes.size, offset + peerMaxPayloadSize)
                    val chunk = if (offset == 0 && end == bytes.size) bytes else bytes.copyOfRange(offset, end)
                    sendMessageInternal(A_WRTE, localId, remoteId, chunk)
                    var ack = next(SideloadPacketWait.Phase.ACK)
                    // Independent stream directions: a peer may pipeline the next
                    // FUSE request before its transport OKAY for the final fragment.
                    if (ack.command == A_WRTE && offset + chunk.size == bytes.size && pendingRequests.isEmpty()) {
                        if (ack.payload.size > 64) return fail(SideloadFailureKind.PROTOCOL, "Invalid pipelined Recovery request")
                        pendingRequests.add(ack)
                        sendMessageInternal(A_OKAY, localId, remoteId, EMPTY_PAYLOAD)
                        ack = next(SideloadPacketWait.Phase.ACK)
                    }
                    if (ack.command == A_CLSE) return transportClosed("Recovery closed the sideload stream before DONEDONE", SideloadFailureKind.PROTOCOL)
                    if (ack.command != A_OKAY) return fail(SideloadFailureKind.PROTOCOL, "Expected ADB OKAY for sideload fragment")
                    offset = end
                } while (offset < bytes.size)
                return null
            }

            run {
                sideloadLoop@ while (result == null) {
                    val queued = pendingRequests.pollFirst()
                    val req = queued ?: next(SideloadPacketWait.Phase.RECOVERY_REQUEST)
                    when (req.command) {
                        A_CLSE -> {
                            result = transportClosed("Recovery closed the sideload stream before DONEDONE", SideloadFailureKind.PROTOCOL)
                        }
                        A_WRTE -> {
                            val reqData = req.payload
                            if (reqData.size > 64) {
                                result = fail(SideloadFailureKind.PROTOCOL, "Oversized Recovery request")
                                continue@sideloadLoop
                            }
                            val ascii = runCatching {
                                String(reqData, Charsets.US_ASCII).trimEnd('\u0000', ' ', '\r', '\n')
                            }.getOrNull().orEmpty()

                            if (ascii == "DONEDONE") {
                                // A queued terminal receipt remains valid if recovery exits
                                // immediately, before the host's transport ACK reaches it.
                                if (queued == null) runCatching { sendMessageInternal(A_OKAY, localId, remoteId, EMPTY_PAYLOAD) }
                                onProgress(100, "ADB Sideload · transfer completed")
                                onLog("✅ Recovery sent DONEDONE — sideload stream completed.")
                                onLog("ℹ️ DONEDONE does not confirm a successful ZIP install. Waiting for the return to Recovery and checking its final log.")
                                result = SideloadResult.TransferComplete
                                break@sideloadLoop
                            }

                            if (queued == null) sendMessageInternal(A_OKAY, localId, remoteId, EMPTY_PAYLOAD)
                            val blockToken = ascii.take(8).trim('\u0000', ' ')
                            val blockNum = blockToken.toIntOrNull()
                            if (blockNum == null) {
                                val hex = reqData.joinToString(" ") { "%02x".format(it) }
                                result = fail(
                                    SideloadFailureKind.PROTOCOL,
                                    "Invalid block request (${reqData.size} bytes): $hex"
                                )
                                continue@sideloadLoop
                            }

                            if (blockNum == -1) {
                                onLog("ℹ️ Recovery reported that block requests are complete; waiting for DONEDONE...")
                                result = sendBlock(EMPTY_PAYLOAD)
                                continue@sideloadLoop
                            }

                            if (blockNum < 0) {
                                result = fail(SideloadFailureKind.PROTOCOL, "Negative sideload block number: $blockNum")
                                continue@sideloadLoop
                            }

                            val offset = blockNum.toLong() * SIDELOAD_BLOCK_SIZE.toLong()
                            if (offset < 0L || offset >= fileSize) {
                                result = fail(
                                    SideloadFailureKind.PROTOCOL,
                                    "Recovery requested a block outside the ZIP: block=$blockNum offset=$offset size=$fileSize"
                                )
                                continue@sideloadLoop
                            }

                            val payloadSize = minOf(SIDELOAD_BLOCK_SIZE.toLong(), fileSize - offset).toInt()
                            val payload = ByteArray(payloadSize)
                            reader.readFullyAt(offset, payload)

                            result = sendBlock(payload)
                            if (result != null) continue@sideloadLoop

                            coverage.acknowledge(blockNum)
                            servedBytes = coverage.bytes
                            val approximateProgress = ((servedBytes * 100L) / fileSize)
                                .toInt()
                                .coerceIn(0, 99)
                            val bucket = approximateProgress / 5
                            if (bucket > lastLoggedBucket) {
                                val displayProgress = (bucket * 5).coerceAtMost(99)
                                onLog("Sideload: ≈$displayProgress% (served $servedBytes bytes, block $blockNum)")
                                val overallProgress = displayProgress
                                onProgress(overallProgress.coerceIn(0, 99), "ADB Sideload · ≈$displayProgress%")
                                lastLoggedBucket = bucket
                            }
                        }

                        else -> {
                            result = fail(
                                SideloadFailureKind.PROTOCOL,
                                "Unexpected ADB command in sideload stream: 0x${req.command.toString(16)}"
                            )
                        }
                    }
                }
            }

            result ?: SideloadResult.Failed(SideloadFailureKind.PROTOCOL, "No final sideload result")
          } catch (e: SideloadPacketWait.Disconnected) {
            transportClosed(e.message.orEmpty())
          } catch (e: CancellationException) {
            onLog("⚠️ ADB Sideload cancelled")
            SideloadResult.Cancelled
          } catch (e: Exception) {
            if (cancelled && !lost()) {
                onLog("⚠️ ADB Sideload cancelled")
                SideloadResult.Cancelled
            } else {
                val message = e.message ?: e.javaClass.simpleName
                onLog("ERROR Sideload: $message")
                // Even at 100%, inactivity is not a Recovery close or an install verdict.
                SideloadResult.Failed(SideloadFailureKind.TRANSPORT, message)
            }
          } finally {
            if (dispatcherGeneration.get() == generation && isConnected) {
                if (remoteId > 0) acknowledgeRemoteClose(localId, remoteId)
                else if (openSent && !openResolved) rememberUnacknowledgedOpen(localId)
            }
          }
        }
    }


    // ─── ADB SYNC / FILE TRANSFER ────────────────────────────────────────────

    internal fun pushPaths(
        localPaths: List<File>, remotePath: String, mode: Int = 0x1A4,
        checkCancelled: () -> Unit = {}
    ): Boolean {
        if (!isConnected || localPaths.isEmpty()) return false
        cancelled = false
        checkCancelled()
        if (localPaths.size == 1) return pushPathInOperation(localPaths.single(), remotePath, mode)

        if (!isValidRemotePath(remotePath)) {
            onLog("❌ adb push: invalid remote path")
            return false
        }
        val directory = remotePath.trimEnd('/') + "/"
        // Legacy SYNC STAT uses lstat. A trailing slash resolves directory links such as /sdcard.
        val destinationStat = statRemotePath(directory, logMissing = false)
        checkCancelled()
        if (cancelled || !isConnected) return false
        if (destinationStat?.isDirectory != true) {
            onLog("❌ adb push: destination must be a directory for multiple sources: $remotePath")
            return false
        }
        return transferBatch(localPaths, "push", checkCancelled) { path ->
            val target = if (path.isDirectory) directory else joinRemotePath(directory, path.name)
            pushPathInOperation(path, target, mode)
        }
    }

    private fun pushPathInOperation(localPath: File, remotePath: String, mode: Int): Boolean {
        if (cancelled || !isConnected) return false
        return when {
            localPath.exists() && localPath.isFile && localPath.canRead() ->
                pushFileInternal(localPath, remotePath, mode, startNewOperation = false)
            localPath.exists() && localPath.isDirectory && localPath.canRead() -> pushDirectory(localPath, remotePath, mode)
            else -> {
                onLog("❌ adb push: local path is unavailable: ${localPath.absolutePath}")
                false
            }
        }
    }

    fun pushFile(localFile: File, remotePath: String, mode: Int = 0x1A4): Boolean =
        pushFileInternal(localFile, remotePath, mode, startNewOperation = true)

    internal data class PushSource(
        val name: String,
        val size: Long?,
        val modifiedSeconds: Int,
        val openInput: () -> InputStream
    )

    internal fun pushDocuments(sources: List<PushSource>, remoteDirectory: String, checkCancelled: () -> Unit): Boolean {
        if (!isConnected || sources.isEmpty()) return false
        cancelled = false
        return transferBatch(sources, "push", checkCancelled) { source ->
            writePushSource(source, joinRemotePath(remoteDirectory, source.name), mode = 0x1A4, checkCancelled = checkCancelled)
        }
    }

    /**
     * Recursive push is one operation. Its nested file sends must never
     * clear a cancellation requested between directory siblings.
     */
    private fun pushFileInternal(
        localFile: File, remotePath: String, mode: Int, startNewOperation: Boolean
    ): Boolean {
        if (startNewOperation) cancelled = false
        if (cancelled || !isConnected) return false

        if (!localFile.exists() || !localFile.isFile || !localFile.canRead()) {
            onLog("❌ adb push: local file is unavailable: ${localFile.absolutePath}")
            return false
        }
        return writePushSource(
            PushSource(localFile.name, localFile.length(), (localFile.lastModified() / 1000L).toInt()) {
                localFile.inputStream()
            },
            remotePath,
            mode
        )
    }

    private fun writePushSource(source: PushSource, remotePath: String, mode: Int, checkCancelled: () -> Unit = {}): Boolean {
        if (!isValidRemotePath(remotePath)) {
            onLog("❌ adb push: invalid remote path")
            return false
        }

        transferProgress("push", "preflight", 0, source.size)
        onLog("-> adb push ${source.name} $remotePath")
        source.size?.let { onLog("Size: $it bytes") }

        fun checkTransfer() {
            checkCancelled()
            ensureTransferConnected()
            if (cancelled) throw AdbTransferGate.Interrupted()
        }
        try {
            checkTransfer()
            // SYNC SEND may unlink the target *before* opening its output. A legacy STAT=0 is
            // both ambiguous and subject to a race, not an exclusive-create guarantee. Never
            // SEND to the final name. Old Recovery peers may support legacy shell and still
            // publish via mv; a true SYNC-only peer cannot safely publish ordinary files.
            if (!supportsShellV2) {
                val receipt = "NEKO_PUSH_MV_" + java.util.UUID.randomUUID()
                val probe = runShellCommandForResult(
                    "command -v mv >/dev/null 2>&1 && command -v rm >/dev/null 2>&1 && echo $receipt",
                    logOutput = false, captureOutput = true
                )
                if (!probe.success || probe.stdout.trim() != receipt) {
                    val detail = "❌ adb push: this peer cannot confirm shell commands required for safe file publication; destination unchanged"
                    if (operationReceipt.get()?.failure != null) onDiagnostic(detail) else onLog(detail)
                    return false
                }
            }
            checkTransfer()
            val bytes = AdbTransferIntegrity.publishPush(remotePath, transfer = { destination ->
                source.openInput().use { input ->
                    checkTransfer()
                    val sync = openAdbStream("sync:") ?: return@use null
                    try {
                        val spec = "$destination,$mode".toByteArray(Charsets.UTF_8)
                        if (!writeSyncRequest(sync, "SEND", spec)) return@use null
                        transferProgress("push", "transfer", 0, source.size)
                        var lastProgress = -1
                        val sent = AdbTransferIntegrity.copyForSync(input, source.size, SYNC_DATA_CHUNK, ::checkTransfer,
                            send = { data, n -> writeSyncData(sync, "DATA", data, n) }) { count ->
                            transferProgress("push", "transfer", count, source.size)
                            source.size?.takeIf { it > 0 }?.let { total ->
                                val progress = (count.toDouble() / total * 100).toInt()
                                if (onTransferProgress == null && (progress >= 100 || progress / 10 != lastProgress / 10)) {
                                    onLog("adb push: $progress% ($count/$total bytes)")
                                    lastProgress = progress
                                }
                            }
                        }
                        checkTransfer()
                        if (!writeSyncIdAndInt(sync, "DONE", source.modifiedSeconds) || !readSyncStatus(sync, "adb push")) null else sent
                    } finally {
                        closeAdbStream(sync)
                    }
                }
            }, publish = { sibling, target ->
                checkTransfer()
                transferProgress("push", "publish", source.size ?: 0L, source.size)
                // -T prevents mv silently placing our file *inside* a directory. The explicit
                // receipt is also required on legacy shell, which cannot report exit status.
                val receipt = "NEKO_MOVED_" + java.util.UUID.randomUUID()
                val cmd = "mv -fT -- ${shellQuote(sibling)} ${shellQuote(target)} && echo $receipt"
                val result = try {
                    runShellCommandForResult(cmd, logOutput = false, captureOutput = true)
                } catch (error: WireFailure) {
                    operationReceipt.get()?.publicationUnconfirmed = true
                    throw error
                }
                (result.success && result.stdout.trim() == receipt).also { ok ->
                    if (!ok) {
                        val detail = "⚠️ adb push: atomic publication was not confirmed; inspect $target before retrying"
                        val observed = operationReceipt.get()
                        if (observed != null && (observed.failure != null || observed.streamIssue != null || noteReaderFailure())) {
                            observed.publicationUnconfirmed = true
                            onDiagnostic(detail)
                        } else onLog(detail)
                    }
                }
            }, clean = { sibling ->
                // Never clear cancellation or reconnect just to clean a staging file.
                if (cancelled || !isConnected || !withoutReceipt { runCatching {
                        val receipt = "NEKO_REMOVED_" + java.util.UUID.randomUUID()
                        val result = runShellCommandForResult(
                            "rm -f -- ${shellQuote(sibling)} && echo $receipt", logOutput = false, captureOutput = true
                        )
                        result.success && result.stdout.trim() == receipt
                    }.onFailure { onDiagnostic(it.stackTraceToString()) }.getOrDefault(false) }) onDiagnostic("ℹ️ adb push: staging file may remain at $sibling")
            }) ?: return false
            onLog("✅ adb push completed: $remotePath ($bytes bytes)")
            return true
        } catch (error: CancellationException) {
            throw error
        } catch (e: Exception) {
            if (stoppedByUser && (e is WireFailure || e is AdbTransferIntegrity.SyncWriteFailed)) throw AdbTransferGate.Interrupted()
            operationError("❌ adb push error: ${e.message ?: e.javaClass.simpleName}", e)
            return false
        }
    }

    private fun pushDirectory(localDir: File, remotePath: String, mode: Int = 0x1A4): Boolean {
        // The batch owns cancellation, including single-path transfers.
        if (cancelled || !isConnected) return false

        if (!localDir.exists() || !localDir.isDirectory || !localDir.canRead()) {
            onLog("❌ adb push: local folder is unavailable: ${localDir.absolutePath}")
            return false
        }
        val cleanRemote = remotePath
        if (!isValidRemotePath(cleanRemote)) {
            onLog("❌ adb push: invalid remote path")
            return false
        }

        val remoteStat = if (cleanRemote.endsWith("/")) null else statRemotePath(cleanRemote, logMissing = false)
        val targetRoot = if (cleanRemote.endsWith("/") || remoteStat?.isDirectory == true) {
            joinRemotePath(cleanRemote.trimEnd('/'), localDir.name)
        } else {
            cleanRemote.trimEnd('/')
        }

        val walker = AdbPushDirectoryWalker(localDir)
        val checkCancelled = {
            ensureTransferConnected()
            if (cancelled) throw AdbTransferGate.Interrupted()
        }
        onLog("-> adb push -r ${localDir.absolutePath} $targetRoot")
        var pushed = 0L
        return try {
            // Maintain the old order: preflight before remote changes, all
            // directories before the first file, files in walkTopDown order.
            // Each pass streams the entries without a full-tree heap List.
            val expected = walker.scan(checkCancelled)
            onLog("ℹ️ Directory: ${expected.directories} folders, ${expected.files} files")

            val afterDirs = walker.visitDirectories(checkCancelled) { dir ->
                val relative = dir.relativeTo(localDir).path.replace(File.separatorChar, '/')
                val remoteDir = if (relative.isBlank() || relative == ".") targetRoot else joinRemotePath(targetRoot, relative)
                if (!ensureRemoteDirectory(remoteDir)) {
                    throw java.io.IOException("Cannot create remote directory: $remoteDir")
                }
            }
            if (afterDirs != expected) {
                throw java.io.IOException("Local directory tree changed while creating remote directories")
            }

            val afterFiles = walker.visitFiles(checkCancelled) { file ->
                val relative = file.relativeTo(localDir).path.replace(File.separatorChar, '/')
                val remoteFile = joinRemotePath(targetRoot, relative)
                onLog("ℹ️ adb push file ${pushed + 1}/${expected.files}: $relative")
                checkCancelled()
                if (!pushFileInternal(file, remoteFile, mode, startNewOperation = false)) {
                    checkCancelled()
                    throw java.io.IOException("ADB push file did not complete: $relative")
                }
                pushed++
            }
            if (afterFiles != expected) {
                throw java.io.IOException("Local directory tree changed while transferring files")
            }
            checkCancelled()
            onLog("✅ adb push directory completed: $pushed files → $targetRoot")
            true
        } catch (_: CancellationException) {
            onLog("⚠️ adb push directory cancelled/disconnected after $pushed files")
            false
        } catch (error: Exception) {
            if (error is WireFailure) {
                recordWireFailure(error)
                onLog("ℹ️ adb push: $pushed files transferred before interruption")
            } else operationError("❌ adb push directory error after $pushed files: ${error.message ?: error.javaClass.simpleName}", error)
            false
        }
    }

    internal fun pullFiles(remotePaths: List<String>, localFile: File, checkCancelled: () -> Unit = {}): Boolean {
        if (!isConnected || remotePaths.isEmpty()) return false
        cancelled = false
        checkCancelled()
        if (remotePaths.size == 1) return pullFileInOperation(remotePaths.single(), localFile, checkCancelled)

        if (!localFile.isDirectory) {
            onLog("❌ adb pull: destination must be a directory for multiple sources: ${localFile.absolutePath}")
            return false
        }
        return transferBatch(remotePaths, "pull", checkCancelled) { path ->
            val name = path.trimEnd('/').substringAfterLast('/')
            // A remote root, current directory or parent directory has no child name to append.
            val target = if (name.isEmpty() || name == "." || name == "..") localFile else File(localFile, name)
            pullFileInOperation(path, target, checkCancelled)
        }
    }

    private fun <T> transferBatch(
        sources: List<T>, operation: String, checkCancelled: () -> Unit, transfer: (T) -> Boolean
    ): Boolean {
        var completed = 0
        try {
            for ((index, source) in sources.withIndex()) {
                checkCancelled()
                if (cancelled || !isConnected) break
                onLog("ℹ️ adb $operation: source ${index + 1}/${sources.size}")
                if (transfer(source)) completed++
                // Never continue a multi-file batch on a transport that already failed.
                if (operationReceipt.get()?.failure != null) break
            }
            return completed == sources.size
        } catch (error: WireFailure) {
            if (!stoppedByUser && !shuttingDown) operationReceipt.get()?.failure = error.kind ?: transportFailureCode
            throw error
        } finally {
            operationReceipt.get()?.let {
                it.completed = completed
                it.total = sources.size
            }
            val detail = "ℹ️ adb $operation: $completed/${sources.size} sources transferred"
            if (operationReceipt.get()?.failure != null) onDiagnostic(detail) else onLog(detail)
        }
    }

    private fun pullFileInOperation(remotePath: String, localFile: File, checkCancelled: () -> Unit): Boolean {
        if (cancelled || !isConnected) return false
        val cleanRemote = remotePath
        if (!isValidRemotePath(cleanRemote)) {
            onLog("❌ adb pull: invalid remote path")
            return false
        }

        transferProgress("pull", "preflight", 0, null)
        val stat = statRemotePath(cleanRemote)
        if (cancelled || !isConnected) return false
        if (stat == null || !stat.exists) {
            onLog("❌ adb pull: remote path not found or unavailable: $cleanRemote")
            return false
        }

        val isLink = (stat.mode and SYNC_MODE_IFMT) == SYNC_MODE_IFLNK
        if (isLink && statRemotePath("${cleanRemote.trimEnd('/')}/", logMissing = false)?.isDirectory == true) {
            return pullDirectory(cleanRemote, localFile, checkCancelled)
        }
        return if (stat.isDirectory) {
            pullDirectory(cleanRemote, localFile, checkCancelled)
        } else {
            // Legacy STAT lstat reports the length of the link, whereas RECV reads the target.
            pullFileSingle(cleanRemote, localFile, stat.size.takeUnless { isLink }, checkCancelled)
        }
    }

    private fun pullFileSingle(remotePath: String, localFile: File, expectedSize: Long?, checkCancelled: () -> Unit): Boolean {
        val probe = AdbPullProbe()
        activePullProbe = probe
        var succeeded = false
        try {
            succeeded = pullFileMeasured(remotePath, localFile, expectedSize, checkCancelled, probe)
            return succeeded
        } finally {
            activePullProbe = null
            val result = when {
                succeeded -> "success"
                stoppedByUser -> "cancelled"
                else -> "incomplete"
            }
            onDiagnostic(probe.summary(if (isWireless) "wifi" else "usb", peerMaxPayloadSize, MAX_PAYLOAD, result))
        }
    }

    private fun pullFileMeasured(remotePath: String, localFile: File, expectedSize: Long?,
                                 checkCancelled: () -> Unit, probe: AdbPullProbe): Boolean {
        val size = expectedSize ?: return pullFileSingleSync(remotePath, localFile, expectedSize, checkCancelled)
        // A v1 lstat is uint32. Never schedule ranges/checkpoints from its
        // low bits (e.g. 4 GiB + 16 MiB would look exactly like 16 MiB).
        if (!supportsStatV2 || !AdbCheckpointedPullPolicy.shouldUse(
                isDeviceMode = peerMode == PeerMode.DEVICE,
                supportsShellV2 = supportsShellV2,
                fileSize = size
            )) {
            return pullFileSingleSync(remotePath, localFile, expectedSize, checkCancelled)
        }

        transferGate.check(checkCancelled)
        val stableStat = statRemotePath(remotePath, logMissing = false)
        transferGate.check(checkCancelled)
        if (stableStat == null) {
            if (!isConnected) return false
            onLog("ℹ️ adb pull: checkpoint preflight unavailable; using standard SYNC")
            return pullFileSingleSync(remotePath, localFile, expectedSize, checkCancelled)
        }
        if (!stableStat.isRegularFile || stableStat.size != size) {
            onLog("❌ adb pull: source changed during checkpoint preflight")
            return false
        }

        if (!checkpointedPullRangeToolAvailable()) {
            transferGate.check(checkCancelled)
            if (!isConnected) return false
            onLog("ℹ️ adb pull: target Toybox lacks byte-range dd; using standard SYNC")
            return pullFileSingleSync(remotePath, localFile, expectedSize, checkCancelled)
        }

        transferGate.check(checkCancelled)
        transferProgress("pull", "remote_sha256", 0, size)
        probe.path = "checkpoint"
        val hashStarted = System.nanoTime()
        val remoteSha256 = try { remoteSha256(remotePath, size) }
            finally { probe.remoteHashNs += System.nanoTime() - hashStarted }
        transferGate.check(checkCancelled)
        if (remoteSha256 == null) {
            if (!isConnected) return false
            onLog("ℹ️ adb pull: remote SHA-256 unavailable; using standard SYNC")
            return pullFileSingleSync(remotePath, localFile, expectedSize, checkCancelled)
        }

        return pullFileCheckpointed(remotePath, localFile, stableStat, remoteSha256, checkCancelled, probe)
    }

    private fun pullFileSingleSync(remotePath: String, localFile: File, expectedSize: Long?, checkCancelled: () -> Unit): Boolean {
        transferGate.check(checkCancelled)
        val cleanRemote = remotePath
        val progressTotal = expectedSize.takeIf { supportsStatV2 }
        val parent = localFile.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            onLog("❌ adb pull: could not create folder: ${parent.absolutePath}")
            return false
        }

        onLog("-> adb pull $cleanRemote ${localFile.absolutePath}")
        if (expectedSize != null && expectedSize >= 0L) {
            onLog("Remote file size: $expectedSize bytes")
        }

        val probe = checkNotNull(activePullProbe)
        probe.path = "sync"
        val openStarted = System.nanoTime()
        val stream = try { openMeasuredStream("sync:", true, probe) } finally { probe.openNs += System.nanoTime() - openStarted }
        if (stream == null) return false
        val tempFile = try {
            FilePublication.temporarySibling(localFile)
        } catch (error: Exception) {
            probe.localId = -1
            closeAdbStream(stream)
            onLog("❌ adb pull: cannot create temporary file: ${error.message}")
            return false
        }
        var receivedBytes = 0L
        transferProgress("pull", "transfer", 0, progressTotal)
        try {
            val pathBytes = cleanRemote.toByteArray(Charsets.UTF_8)
            if (!writeSyncRequest(stream, "RECV", pathBytes)) return false

            RandomAccessFile(tempFile, "rw").use { raf ->
                raf.setLength(0)
                val writer = AdbPullWriter(raf, probe)
                while (!cancelled) {
                    val header = readSyncHeader(stream) ?: return false
                    when (header.id) {
                        "DATA" -> {
                            if (header.value < 0 || header.value > SYNC_DATA_CHUNK * 4) {
                                onLog("❌ adb pull: invalid size DATA=${header.value}")
                                return false
                            }
                            if (!readAdbStreamSegments(stream, header.value) { data, off, len ->
                                transferGate.check(checkCancelled)
                                writer.write(data, off, len)
                            }) return false
                            val previousBytes = receivedBytes
                            receivedBytes += header.value.toLong()
                            if (probe.meterDue(receivedBytes, progressTotal)) {
                                transferProgress("pull", "transfer", receivedBytes, progressTotal)
                            }
                            if (expectedSize != null && expectedSize > 0L) {
                                val previousProgress = ((previousBytes * 100L) / expectedSize).toInt().coerceAtMost(100)
                                val progress = ((receivedBytes * 100L) / expectedSize).toInt().coerceAtMost(100)
                                if (onTransferProgress == null && (progress >= 100 || progress / 10 != previousProgress / 10)) {
                                    onLog("adb pull: $progress% ($receivedBytes/$expectedSize bytes)")
                                }
                            } else if (onTransferProgress == null && (receivedBytes == header.value.toLong() || receivedBytes % (1024L * 1024L) < header.value)) {
                                onLog("adb pull: received $receivedBytes bytes")
                            }
                        }
                        "DONE" -> {
                            val sizeMatches = if (supportsStatV2 && expectedSize != null &&
                                !(expectedSize == 0L && AdbSyncSizePolicy.mayReportVirtualZero(cleanRemote))) {
                                receivedBytes == expectedSize
                            } else AdbSyncSizePolicy.matchesLegacyStat(expectedSize, receivedBytes)
                            if (!sizeMatches) {
                                onLog("❌ adb pull: incomplete or changed file ($receivedBytes bytes, STAT=$expectedSize)")
                                return false
                            }
                            transferProgress("pull", "publish", receivedBytes, progressTotal)
                            transferGate.check(checkCancelled)
                            writer.flush()
                            val syncStarted = System.nanoTime()
                            try { raf.fd.sync() } finally { probe.syncNs += System.nanoTime() - syncStarted }
                            probe.syncs++
                            probe.durable = receivedBytes
                            transferGate.commit(checkCancelled) { FilePublication.replace(tempFile, localFile) }
                            onLog("✅ adb pull completed: ${localFile.absolutePath} ($receivedBytes bytes)")
                            return true
                        }
                        "FAIL" -> {
                            val message = readSyncString(stream, header.value)
                            onLog("❌ adb pull FAIL: $message")
                            return false
                        }
                        else -> {
                            onLog("❌ adb pull: unexpected sync id=${header.id}")
                            return false
                        }
                    }
                }
            }

            if (noteReaderFailure()) onDiagnostic("adb pull: SYNC interrupted") else onLog("⚠️ adb pull cancelled")
            return false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            operationError("❌ adb pull error: ${e.message ?: e.javaClass.simpleName}", e)
            return false
        } finally {
            runCatching {
                if (tempFile.exists() && !tempFile.delete()) {
                    onLog("ℹ️ adb pull: temporary file was not deleted")
                }
            }.onFailure { error ->
                onLog("ℹ️ adb pull: temporary file cleanup skipped (${error.javaClass.simpleName})")
            }
            probe.localId = -1
            closeAdbStream(stream)
        }
    }

    private fun checkpointedPullRangeToolAvailable(): Boolean {
        val probe = runShellCommandForResult(
            "toybox dd if=/dev/null of=/dev/null iflag=skip_bytes,count_bytes skip=0 count=0 status=none",
            logOutput = false,
            captureOutput = false
        )
        return probe.success
    }

    private fun remoteSha256(remotePath: String, size: Long): String? {
        // Hashing several GiB legitimately produces no output for >30 seconds.
        // Allow idle *between* frames, with a finite size-scaled helper deadline.
        val previous = captureReadDeadlineNs
        val budgetMs = (60_000L + size / 1024L).coerceIn(60_000L, 30L * 60L * 1000L)
        val deadline = System.nanoTime() + budgetMs * 1_000_000L
        captureReadDeadlineNs = previous?.let { minOf(it, deadline) } ?: deadline
        return try {
            val result = runShellCommandForResult(
                "sha256sum " + shellQuote(remotePath), logOutput = false,
                captureOutput = true, allowCommandSilence = true
            )
            if (result.success) AdbCheckpointedPullPolicy.parseSha256Sum(result.stdout) else null
        } finally {
            captureReadDeadlineNs = previous
        }
    }

    private fun pullFileCheckpointed(
        remotePath: String,
        localFile: File,
        stableStat: SyncStat,
        remoteSha256: String,
        checkCancelled: () -> Unit,
        probe: AdbPullProbe
    ): Boolean {
        val parent = localFile.absoluteFile.parentFile
        if (parent == null || (!parent.exists() && !parent.mkdirs())) {
            onLog("❌ adb pull: could not create destination folder")
            return false
        }

        val checkpoint = File(
            parent,
            AdbCheckpointedPullPolicy.checkpointFileName(
                localFile.absolutePath,
                remotePath,
                stableStat.size,
                stableStat.mtime,
                remoteSha256
            )
        )
        onLog("-> adb pull " + remotePath + " " + localFile.absolutePath)
        onLog("Remote file size: " + stableStat.size + " bytes")
        val maxRangeBytes = if (isWireless) AdbCheckpointedPullPolicy.RANGE_BYTES else AdbCheckpointedPullPolicy.WINDOW_BYTES
        onDiagnostic("ℹ️ Large-file Pull: up to $maxRangeBytes bytes per verified range, manual-reconnect resume enabled")
        onLog("ℹ️ Remote SHA-256: " + remoteSha256)

        val cursor = AdbPullCursor(checkpoint, stableStat.size) { probe.cursorFsyncs++ }
        fun cursorAt(bytes: Long) {
            val started = System.nanoTime()
            try { cursor.persist(bytes) }
            finally { probe.cursorNs += System.nanoTime() - started }
        }
        return try {
            RandomAccessFile(checkpoint, "rw").use { raf ->
                val physical = raf.length()
                val cursorStarted = System.nanoTime()
                var committed = try { cursor.recover(physical) }
                    finally { probe.cursorNs += System.nanoTime() - cursorStarted }
                if (committed != physical) {
                    onDiagnostic("ADB pull: discarding uncommitted tail; physical=$physical committed=$committed")
                    transferGate.commit(checkCancelled) { raf.setLength(committed) }
                    raf.fd.sync()
                }
                if (committed > 0L) {
                    onLog("↻ adb pull: resuming from durable checkpoint " + committed + "/" + stableStat.size + " bytes")
                }

                probe.durable = committed
                probe.readStartOffset = committed
                val writer = AdbPullWriter(raf, probe)
                transferProgress("pull", "transfer", committed, stableStat.size)
                fun meter(bytes: Long) {
                    if (!probe.meterDue(bytes, stableStat.size)) return
                    val percent = (bytes.toDouble() * 100.0 / stableStat.size).toInt().coerceIn(0, 100)
                    transferProgress("pull", "transfer", bytes, stableStat.size)
                    onProgress(percent, "Pull $bytes/${stableStat.size} bytes")
                }
                val recovery = AdbPullCommitWindow(committed, stableStat.size, isWireless, ::cursorAt)
                try {
                    while (!cancelled) {
                        transferGate.check(checkCancelled)
                        val range = AdbCheckpointedPullPolicy.nextRange(stableStat.size, committed, wireless = isWireless) ?: break
                        raf.seek(range.offset)
                        var durable = false
                        try {
                            if (!pullShellV2Range(remotePath, writer, range, checkCancelled, probe, ::meter)) return false
                            transferGate.check(checkCancelled)
                            writer.flush()
                            recovery.accept(range.offset + range.length) {
                                val syncStarted = System.nanoTime()
                                try { raf.fd.sync() } finally { probe.syncNs += System.nanoTime() - syncStarted }
                                probe.syncs++
                            }
                            durable = true
                        } finally {
                            // Includes thrown IO/cancel, not just a false return. A partial
                            // last range must never invalidate earlier durable checkpoints.
                            if (!durable) {
                                try {
                                    raf.setLength(range.offset)
                                    raf.fd.sync()
                                    if (range.offset > 0) onLog("ℹ️ adb pull: durable checkpoint retained at ${range.offset} bytes")
                                } catch (rollback: IOException) {
                                    onLog("❌ adb pull: could not roll back incomplete checkpoint range: ${rollback.message}")
                                }
                            }
                        }

                        val previous = committed
                        committed = range.offset + range.length.toLong()
                        val previousProgress = ((previous * 100L) / stableStat.size).toInt().coerceAtMost(100)
                        val progress = ((committed * 100L) / stableStat.size).toInt().coerceAtMost(100)
                        if (onTransferProgress == null && (progress >= 100 || progress / 10 != previousProgress / 10)) {
                            onLog("adb pull: " + progress + "% (" + committed + "/" + stableStat.size + " bytes)")
                        }
                    }
                } finally {
                    try { recovery.retainOnStop() } catch (meta: IOException) {
                        // Keep the original operation/cancel error. On retry the older cursor
                        // trims this tail; never infer resumability from the visible file length.
                        onDiagnostic("ADB pull: retained earlier checkpoint after metadata failure: ${meta.message}")
                    }
                    probe.durable = recovery.saved
                }

                if (cancelled) {
                    if (noteReaderFailure()) onDiagnostic("adb pull: transport interrupted, completed checkpoint ranges preserved")
                    else onLog("⚠️ adb pull cancelled; completed checkpoint ranges were preserved")
                    return false
                }

                transferGate.check(checkCancelled)
                val after = statRemotePath(remotePath, logMissing = false)
                transferGate.check(checkCancelled)
                if (after == null) {
                    onLog("⚠️ adb pull: final source STAT unavailable; completed checkpoint preserved")
                    return false
                }
                if (!after.isRegularFile || after.size != stableStat.size || after.mtime != stableStat.mtime) {
                    transferGate.commit(checkCancelled) { raf.setLength(0L) }
                    raf.fd.sync()
                    cursorAt(0L)
                    probe.durable = 0L
                    onLog("❌ adb pull: remote source changed while reading; checkpoint discarded")
                    return false
                }

                transferProgress("pull", "local_sha256", committed, stableStat.size)
                val localHashStarted = System.nanoTime()
                val localSha256 = try { AdbTransferIntegrity.sha256(checkpoint) { transferGate.check(checkCancelled) } }
                    finally { probe.localHashNs += System.nanoTime() - localHashStarted }
                if (!localSha256.equals(remoteSha256, ignoreCase = true)) {
                    transferGate.commit(checkCancelled) { raf.setLength(0L) }
                    raf.fd.sync()
                    cursorAt(0L)
                    probe.durable = 0L
                    onLog("❌ adb pull: SHA-256 mismatch; checkpoint discarded")
                    onLog("Remote SHA-256: " + remoteSha256)
                    onLog("Local SHA-256:  " + localSha256)
                    return false
                }
                onLog("✅ adb pull SHA-256 verified: " + localSha256)
            }

            transferProgress("pull", "publish", stableStat.size, stableStat.size)
            transferGate.commit(checkCancelled) { FilePublication.replace(checkpoint, localFile) }
            try { cursor.clear() } catch (e: IOException) {
                // Publication already committed; stale metadata contains no file data.
                onDiagnostic("ADB pull: published file, cursor cleanup failed: ${e.message}")
            }
            onLog("✅ adb pull completed: " + localFile.absolutePath + " (" + stableStat.size + " bytes)")
            true
        } catch (cancel: CancellationException) {
            if (noteReaderFailure()) onDiagnostic("adb pull: transport interrupted, completed checkpoint ranges preserved")
            else onLog("⚠️ adb pull cancelled; completed checkpoint ranges were preserved")
            throw cancel
        } catch (error: Exception) {
            operationError("❌ adb pull checkpoint error: " + (error.message ?: error.javaClass.simpleName), error)
            false
        }
    }

    private fun pullShellV2Range(
        remotePath: String,
        output: AdbPullWriter,
        range: AdbCheckpointedPullPolicy.Range,
        checkCancelled: () -> Unit,
        probe: AdbPullProbe,
        meter: (Long) -> Unit
    ): Boolean {
        val command =
            "toybox dd if=" + shellQuote(remotePath) +
                " bs=${AdbCheckpointedPullPolicy.REMOTE_BLOCK_BYTES} iflag=skip_bytes,count_bytes skip=" + range.offset +
                " count=" + range.length +
                " status=none"
        val start = System.nanoTime()
        val stream = try { openMeasuredStream("shell,v2,raw:" + command, false, probe) }
            finally { probe.openNs += System.nanoTime() - start }
        if (stream == null) return false
        probe.ranges++
        var exitCode: Int? = null
        var received = 0L
        val stderr = StringBuilder()

        try {
            val stdinCloseAcked = writeShellPacket(
                stream,
                SHELL_ID_CLOSE_STDIN,
                EMPTY_PAYLOAD,
                allowBufferedEarlyClose = true
            )
            if (!ShellV2EarlyClosePolicy.mayDrainAfterCloseStdin(
                    stdinCloseAcked,
                    stream.closed,
                    pendingByteCount(stream),
                    cancelled
                )) {
                return false
            }

            while (!cancelled && (!stream.closed || pendingByteCount(stream) > 0)) {
                val header = readShellPacketHeader(stream)
                if (header == null) {
                    if (!stream.closed || stream.partialFrame) return false
                    break
                }
                if (exitCode != null) {
                    onDiagnostic("ADB pull: trailing shell frame after range EXIT")
                    return false
                }
                when (header.id) {
                    SHELL_ID_STDOUT -> {
                        val next = received + header.length
                        if (next > range.length.toLong()) {
                            onLog("❌ adb pull range produced more bytes than requested")
                            return false
                        }
                        if (!readAdbStreamSegments(stream, header.length) { data, off, len ->
                            transferGate.check(checkCancelled)
                            output.write(data, off, len)
                        }) return false
                        received = next
                        meter(range.offset + received)
                    }
                    SHELL_ID_STDERR -> {
                        val data = readAdbStreamExact(stream, header.length) ?: return false
                        if (stderr.length < 4096) {
                            val text = String(data, Charsets.UTF_8)
                            stderr.append(text.take(4096 - stderr.length))
                        }
                    }
                    SHELL_ID_EXIT -> {
                        val data = readAdbStreamExact(stream, header.length) ?: return false
                        exitCode = ShellV2EarlyClosePolicy.completeExitCode(header.length, data)
                            ?: return false
                    }
                    SHELL_ID_STDIN, SHELL_ID_CLOSE_STDIN -> {
                        if (header.length > 0 && readAdbStreamExact(stream, header.length) == null) {
                            return false
                        }
                    }
                    else -> {
                        if (header.length > 0 && readAdbStreamExact(stream, header.length) == null) {
                            return false
                        }
                    }
                }
            }

            if (cancelled) return false
            if (exitCode != 0) {
                val detail = stderr.toString().trim()
                onLog(
                    "❌ adb pull range command failed: exit=" + (exitCode?.toString() ?: "missing") +
                        if (detail.isNotEmpty()) ", stderr=" + detail else ""
                )
                return false
            }
            if (received != range.length.toLong()) {
                onLog(
                    "❌ adb pull range incomplete: " + received + "/" + range.length +
                        " bytes at offset " + range.offset
                )
                return false
            }
            return true
        } finally {
            probe.localId = -1
            if (isConnected) closeAdbStream(stream) else stream.closed = true
        }
    }

    private fun pullDirectory(remoteDir: String, localDir: File, checkCancelled: () -> Unit): Boolean {
        if (cancelled || !isConnected) return false

        if (localDir.exists() && localDir.isFile) {
            onLog("❌ adb pull: remote path is a directory, but local path is a file: ${localDir.absolutePath}")
            return false
        }
        if (!localDir.exists() && !localDir.mkdirs()) {
            onLog("❌ adb pull: could not create local folder: ${localDir.absolutePath}")
            return false
        }

        onLog("-> adb pull -r $remoteDir ${localDir.absolutePath}")
        val listCommand = "cd ${shellQuote(remoteDir)} && printf 'AFT_DIRS_BEGIN\\0' && find . -type d -print0 && printf 'AFT_FILES_BEGIN\\0' && find . -type f -print0 && printf 'AFT_DONE\\0'"
        // The shell has already spooled complete raw stdout to durable disk.
        // A recursive find may enumerate hundreds of thousands of paths, so do
        // not duplicate the entire listing into a heap String before parsing.
        val listResult = runShellCommandForResult(listCommand, logOutput = false, captureOutput = false)
        if (!listResult.success) {
            val detail = "❌ adb pull: could not list files in the remote directory"
            if (operationReceipt.get()?.failure != null) onDiagnostic(detail) else onLog(detail)
            return false
        }

        val sections = try {
            val stdoutFile = requireNotNull(listResult.rawStdoutFile) {
                "Missing persistent ADB shell stdout evidence"
            }
            stdoutFile.reader(Charsets.UTF_8).use { reader ->
                AdbPullPathPolicy.parseListing(reader)
            }.also { (dirs, files) ->
                (dirs + files).forEach { AdbPullPathPolicy.destination(localDir, it) }
            }
        } catch (error: Exception) {
            onLog("❌ adb pull: unsafe or incomplete directory listing: ${error.message}")
            return false
        }
        val dirs = sections.first
        val files = sections.second
        onLog("ℹ️ Remote directory: ${dirs.size} folders, ${files.size} files")

        dirs.forEach { relative ->
            if (cancelled) return false
            val localSubDir = try { AdbPullPathPolicy.destination(localDir, relative) } catch (error: Exception) {
                onLog("❌ adb pull: destination changed: ${error.message}")
                return false
            }
            if (!localSubDir.exists() && !localSubDir.mkdirs()) {
                onLog("❌ adb pull: could not create local folder: ${localSubDir.absolutePath}")
                return false
            }
        }

        var pulled = 0
        files.forEach { relative ->
            if (cancelled) return false
            val cleanRelative = AdbPullPathPolicy.normalize(relative)
            val remoteFile = joinRemotePath(remoteDir.trimEnd('/'), cleanRelative)
            val localTarget = try { AdbPullPathPolicy.destination(localDir, relative) } catch (error: Exception) {
                onLog("❌ adb pull: destination changed: ${error.message}")
                return false
            }
            val stat = statRemotePath(remoteFile, logMissing = false)
            onLog("ℹ️ adb pull file ${pulled + 1}/${files.size}: $cleanRelative")
            if (!pullFileSingle(remoteFile, localTarget, stat?.size?.takeIf { it >= 0L }, checkCancelled)) return false
            pulled++
        }

        return if (cancelled) {
            onLog("⚠️ adb pull directory cancelled")
            false
        } else {
            onLog("✅ adb pull directory completed: $pulled files → ${localDir.absolutePath}")
            true
        }
    }

    fun installPackage(packageFile: File, options: List<String>, checkCancelled: () -> Unit = {}): Boolean {
        checkCancelled()
        if (!packageFile.exists() || !packageFile.isFile || !packageFile.canRead()) {
            onLog("❌ adb install: file is unavailable: ${packageFile.absolutePath}")
            return false
        }

        return when (packageFile.extension.lowercase()) {
            "apk" -> installApk(packageFile, options)
            "apks", "xapk" -> installPackageArchive(packageFile, options, checkCancelled)
            else -> {
                onLog("⚠️ adb install: unknown extension .${packageFile.extension}. Trying as APK.")
                installApk(packageFile, options)
            }
        }
    }

    fun installApk(apkFile: File, options: List<String>): Boolean {
        if (!apkFile.exists() || !apkFile.isFile || !apkFile.canRead()) {
            onLog("❌ adb install: APK is unavailable: ${apkFile.absolutePath}")
            return false
        }
        val safeName = apkFile.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val remotePath = "/data/local/tmp/aft-${System.currentTimeMillis()}-$safeName"
        val installOptions = options.filter { it.isNotBlank() }
        onLog("-> adb install ${installOptions.joinToString(" ")} ${apkFile.name}".trim())
        if (!pushFile(apkFile, remotePath, 0x1A4)) return false

        val optionText = installOptions.joinToString(" ") { shellQuote(it) }
        val command = buildString {
            append("pm install")
            if (optionText.isNotBlank()) append(' ').append(optionText)
            append(' ').append(shellQuote(remotePath))

        }
        onLog("ℹ️ APK temporarily uploaded to $remotePath")
        onLog("ℹ️ Starting package manager on the target device")
        return runPackageManagerStep(command, cleanup = "rm -f -- ${shellQuote(remotePath)}").success
    }

    private fun installPackageArchive(archiveFile: File, options: List<String>, operationCheck: () -> Unit): Boolean {
        if (!isConnected) return false
        operationCheck()
        cancelled = false
        val check = { operationCheck(); checkArchiveCancellation() }
        val keyDirectory = adbKeyStore.directory
        val cacheRoot = File(keyDirectory.parentFile ?: keyDirectory, "adb-package-cache")
        onLog("-> adb install ${options.joinToString(" ")} ${archiveFile.name}".trim())
        onLog("ℹ️ Container ${archiveFile.extension.uppercase()}: extracting APK files")
        return try {
            PackageArchiveExtractor.withWorkspace(cacheRoot) { workDir ->
                val contents = extractPackageArchiveContents(archiveFile, workDir, check)
                val extracted = contents.apks
                if (extracted.isEmpty()) {
                    onLog("❌ No APK files found in the container: ${archiveFile.name}")
                    return@withWorkspace false
                }
                if (contents.obbs.isNotEmpty()) onLog("ℹ️ Found OBB files in the container: ${contents.obbs.size}")
                val selected = selectArchiveApksForInstall(extracted)
                onLog("ℹ️ Selected APKs for installation: ${selected.size}")
                selected.forEachIndexed { index, item -> onLog("   ${index + 1}. ${item.file.name} ← ${item.entryName}") }
                check()
                val installOk = if (selected.size == 1) installApk(selected.first().file, options)
                    else installMultipleApks(selected.map { it.file }, options)
                if (!installOk) return@withWorkspace false
                check()
                pushArchiveObbs(contents.obbs, contents.manifestPackageName)
            }
        } catch (cancelled: CancellationException) {
            onLog("⚠️ Package preparation cancelled; installation was not continued")
            throw cancelled
        } catch (e: Exception) {
            onLog("❌ adb install: container processing error ${archiveFile.name}: ${e.message ?: e.javaClass.simpleName}")
            false
        }
    }

    private fun checkArchiveCancellation() {
        if (cancelled) throw CancellationException("Package extraction cancelled")
    }

    private fun extractPackageArchiveContents(archiveFile: File, workDir: File, checkCancelled: () -> Unit): PackageArchiveContents {
        var manifestPackageName: String? = null
        var lastProgressAt = 0L
        val extracted = PackageArchiveExtractor.extract(archiveFile, workDir,
            checkCancelled = checkCancelled,
            onManifest = { input ->
                val text = input.readBytesLimited(2 * 1024 * 1024, checkCancelled).toString(Charsets.UTF_8)
                manifestPackageName = extractPackageNameFromManifestText(text) ?: manifestPackageName
            },
            onSkipped = { onLog("⚠️ Skipped unsafe path in archive: $it") },
            onProgress = { copied, total ->
                val now = android.os.SystemClock.elapsedRealtime()
                if (copied == 0L || copied == total || now - lastProgressAt >= 250L) {
                    val percent = if (total > 0) (copied.toDouble() * 100 / total).toInt().coerceIn(0, 100) else -1
                    onProgress(percent, "Extracting APK/OBB: $copied / $total bytes")
                    lastProgressAt = now
                }
            },
            availableSpace = { android.os.StatFs(it.absolutePath).availableBytes })
        checkCancelled()
        val apks = extracted.filterNot { it.obb }.map { ExtractedArchiveApk(it.file, it.entryName) }
        val obbs = extracted.filter { it.obb }.map { ExtractedArchiveObb(it.file, it.entryName, extractObbPackageNameFromPath(it.entryName)) }
        onLog("ℹ️ Found APK files in the container: ${apks.size}")
        manifestPackageName?.let { onLog("ℹ️ package_name from manifest.json: $it") }
        return PackageArchiveContents(apks, obbs, manifestPackageName)
    }

    private fun pushArchiveObbs(obbs: List<ExtractedArchiveObb>, manifestPackageName: String?): Boolean {
        if (obbs.isEmpty()) return true
        var ok = true
        obbs.forEachIndexed { index, obb ->
            if (cancelled) return false
            val packageName = obb.packageNameFromPath ?: manifestPackageName
            if (packageName.isNullOrBlank()) {
                onLog("⚠️ OBB ${obb.entryName}: package was not detected, file was not sent. Extract the XAPK and run adb push manually.")
                ok = false
                return@forEachIndexed
            }
            val remoteDir = remoteObbDirectory(packageName)
            val remoteName = obb.entryName.substringAfterLast('/').ifBlank { obb.file.name.removePrefix("obb-") }
            val remotePath = "$remoteDir/$remoteName"
            onLog("ℹ️ OBB ${index + 1}/${obbs.size}: ${obb.entryName} → $remotePath")
            val mkdirResult = runShellCommandForResult("mkdir -p ${shellQuote(remoteDir)}", logOutput = false)
            if (!mkdirResult.success) {
                onLog("❌ Could not create folder OBB: $remoteDir")
                ok = false
                return@forEachIndexed
            }
            if (!pushFile(obb.file, remotePath, 0x1A4)) {
                ok = false
                return@forEachIndexed
            }
        }
        if (ok) onLog("✅ OBB files sent")
        return ok
    }

    private fun extractObbPackageNameFromPath(entryName: String): String? {
        val parts = entryName.replace('\\', '/').split('/').filter { it.isNotBlank() }
        for (i in 0 until parts.size - 2) {
            if (parts[i].equals("Android", ignoreCase = true) && parts[i + 1].equals("obb", ignoreCase = true)) {
                val candidate = parts[i + 2]
                if (isValidPackageName(candidate)) return candidate
            }
        }
        return null
    }

    private fun extractPackageNameFromManifestText(text: String): String? {
        val patterns = listOf(
            Regex("\"package_name\"\\s*:\\s*\"([^\"]+)\""),
            Regex("\"packageName\"\\s*:\\s*\"([^\"]+)\""),
            Regex("\"package\"\\s*:\\s*\"([^\"]+)\"")
        )
        patterns.forEach { regex ->
            val candidate = regex.find(text)?.groupValues?.getOrNull(1)
            if (!candidate.isNullOrBlank() && isValidPackageName(candidate)) return candidate
        }
        return null
    }

    private fun isValidPackageName(value: String): Boolean =
        Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$").matches(value)

    private fun java.io.InputStream.readBytesLimited(limit: Int, checkCancelled: () -> Unit): ByteArray {
        val buffer = ByteArray(8192)
        val out = java.io.ByteArrayOutputStream()
        var total = 0
        while (true) {
            checkCancelled()
            val read = read(buffer)
            checkCancelled()
            if (read <= 0) break
            total += read
            if (total > limit) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun selectArchiveApksForInstall(apks: List<ExtractedArchiveApk>): List<ExtractedArchiveApk> {
        val universal = apks.firstOrNull { it.entryName.substringAfterLast('/').equals("universal.apk", ignoreCase = true) }
        if (universal != null) {
            onLog("ℹ️ Found universal.apk — using single APK installation instead of a split set")
            return listOf(universal)
        }

        val nonStandalone = apks.filterNot {
            val path = it.entryName.replace('\\', '/').lowercase()
            path.startsWith("standalones/") || path.contains("/standalones/")
        }
        val splitLike = nonStandalone.filter {
            val path = it.entryName.replace('\\', '/').lowercase()
            path.startsWith("splits/") || path.contains("/splits/") || isBaseApkLike(it) || isConfigSplitLike(it)
        }
        val splitSet = if (splitLike.any { isBaseApkLike(it) }) splitLike else emptyList()
        if (splitSet.isNotEmpty()) {
            onLog("ℹ️ Found split set with base APK")
            return sortApksForInstall(splitSet)
        }

        val xapkSet = apks.filter { isBaseApkLike(it) || isConfigSplitLike(it) }
        if (xapkSet.any { isBaseApkLike(it) }) {
            onLog("ℹ️ Found XAPK/APK set with base/config split")
            return sortApksForInstall(xapkSet)
        }

        val standalone = apks.filter {
            val path = it.entryName.replace('\\', '/').lowercase()
            path.startsWith("standalones/") || path.contains("/standalones/")
        }
        if (standalone.size == 1) {
            onLog("ℹ️ Found one standalone APK")
            return standalone
        }
        if (standalone.size > 1) {
            onLog("⚠️ The container has multiple standalone APKs. The first one was selected automatically; for exact selection, extract the archive and install the required APK manually.")
            return listOf(standalone.first())
        }

        if (apks.size > 1) {
            onLog("⚠️ Could not confidently detect the base/split structure. Trying to install all APKs from the container.")
        }
        return sortApksForInstall(apks)
    }

    private fun sortApksForInstall(apks: List<ExtractedArchiveApk>): List<ExtractedArchiveApk> =
        apks.sortedWith(
            compareBy<ExtractedArchiveApk> { archiveApkInstallRank(it) }
                .thenBy { it.entryName.lowercase() }
        )

    private fun archiveApkInstallRank(item: ExtractedArchiveApk): Int = when {
        isPrimaryBaseApkLike(item) -> 0
        isBaseApkLike(item) -> 1
        isConfigSplitLike(item) -> 2
        else -> 3
    }

    private fun isPrimaryBaseApkLike(item: ExtractedArchiveApk): Boolean {
        val name = item.entryName.substringAfterLast('/').lowercase()
        return name == "base.apk" || name == "base_master.apk" || name == "base-master.apk"
    }

    private fun isBaseApkLike(item: ExtractedArchiveApk): Boolean {
        val name = item.entryName.substringAfterLast('/').lowercase()
        return isPrimaryBaseApkLike(item) || name.startsWith("base-")
    }

    private fun isConfigSplitLike(item: ExtractedArchiveApk): Boolean {
        val name = item.entryName.substringAfterLast('/').lowercase()
        return name.startsWith("split_config.") || name.startsWith("config.") || name.contains("split_config")
    }

    fun installMultipleApks(apkFiles: List<File>, options: List<String>): Boolean {
        if (!isConnected) return false
        cancelled = false

        val files = apkFiles.distinctBy { it.absolutePath }
        if (files.size < 2) {
            onLog("❌ adb install-multiple: requires at least 2 APK files")
            return false
        }
        files.forEach { file ->
            if (!file.exists() || !file.isFile || !file.canRead()) {
                onLog("❌ adb install-multiple: APK is unavailable: ${file.absolutePath}")
                return false
            }
        }

        val installOptions = options.filter { it.isNotBlank() }
        val stamp = System.currentTimeMillis()
        val remoteFiles = files.mapIndexed { index, file ->
            val safeName = file.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
            file to "/data/local/tmp/aft-session-$stamp-$index-$safeName"
        }

        onLog("-> adb install-multiple ${installOptions.joinToString(" ")} ${files.joinToString(" ") { it.name }}".trim())
        onLog("ℹ️ Split APK: ${files.size} files. Using package-manager session API.")

        var sessionId: String? = null
        try {
            remoteFiles.forEach { (file, remotePath) ->
                if (!pushFile(file, remotePath, 0x1A4)) return false
            }

            val optionText = installOptions.joinToString(" ") { shellQuote(it) }
            val hasSessionSizeOption = installOptions.any { it == "-S" || it == "--size" }
            val totalSize = files.sumOf { it.length() }
            val createCommand = buildString {
                append("pm install-create")
                if (!hasSessionSizeOption) append(" -S ").append(totalSize)
                if (optionText.isNotBlank()) append(' ').append(optionText)
            }
            // install-create is an explicit metadata parser: retain its full text result.
            val createResult = runPackageManagerStep(createCommand)
            if (!createResult.success) {
                onLog("❌ install-multiple: pm install-create failed")
                return false
            }

            sessionId = parseInstallSessionId(createResult.combinedOutput())
            if (sessionId.isNullOrBlank()) {
                onLog("❌ install-multiple: could not determine session id from pm install-create output")
                return false
            }
            onLog("ℹ️ install session: $sessionId")

            remoteFiles.forEachIndexed { index, (file, remotePath) ->
                if (cancelled) return false
                val splitName = buildSplitName(index, file)
                val writeCommand = "pm install-write -S ${file.length()} $sessionId ${shellQuote(splitName)} ${shellQuote(remotePath)}"
                onLog("ℹ️ install-write ${index + 1}/${remoteFiles.size}: $splitName")
                val writeResult = runPackageManagerStep(writeCommand)
                if (!writeResult.success) {
                    onLog("❌ install-multiple: install-write error for ${file.name}")
                    abandonInstallSession(sessionId)
                    return false
                }
            }

            val commitResult = runPackageManagerStep("pm install-commit $sessionId")
            return if (commitResult.success) {
                onLog("✅ adb install-multiple completed")
                true
            } else {
                onLog("❌ install-multiple: pm install-commit failed")
                abandonInstallSession(sessionId)
                false
            }
        } catch (e: Exception) {
            onLog("❌ adb install-multiple error: ${e.message ?: e.javaClass.simpleName}")
            sessionId?.let { abandonInstallSession(it) }
            return false
        } finally {
            val cleanup = remoteFiles.joinToString(" ") { (_, remotePath) -> shellQuote(remotePath) }
            if (cleanup.isNotBlank() && isConnected && !cancelled) {
                runShellCommandForResult("rm -f $cleanup", logOutput = false)
            }
        }
    }

    /** Legacy shell CLSE is not a process status. Capture a per-step exit receipt,
     * before cleanup can overwrite $?, and require the PM success response. */
    private fun runPackageManagerStep(command: String, cleanup: String? = null): ShellResult {
        val marker = "AFT_PM_INSTALL_RC_" + java.util.UUID.randomUUID()
        val wrapped = buildString {
            append(command).append("; rc=\$?; ")
            cleanup?.let { append(it).append("; ") }
            append("printf '\\n%s:%s\\n' ").append(marker).append(" \"\$rc\"; exit \$rc")
        }
        val result = runShellCommandForResult(wrapped, captureOutput = true, allowCommandSilence = true)
        val accepted = result.success && AdbPmReceipt.accepts(result.stdout, result.stderr, marker)
        if (!accepted && !cancelled) onLog("❌ Package Manager success was not confirmed")
        return result.copy(success = accepted)
    }

    private fun abandonInstallSession(sessionId: String) {
        if (sessionId.isBlank()) return
        onLog("ℹ️ Cancelling install session $sessionId")
        runShellCommandForResult("pm install-abandon $sessionId", logOutput = false)
    }

    private fun parseInstallSessionId(output: String): String? {
        val bracketMatch = Regex("\\[(\\d+)]").find(output)
        if (bracketMatch != null) return bracketMatch.groupValues[1]
        return Regex("(?i)session\\s+(\\d+)").find(output)?.groupValues?.getOrNull(1)
    }

    private fun buildSplitName(index: Int, file: File): String {
        val clean = file.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val withoutExtractPrefix = clean.replace(Regex("^\\d{3}-"), "")
        val lower = withoutExtractPrefix.lowercase()
        return if (index == 0 && (lower.startsWith("base") || lower == "base_master.apk" || lower == "base-master.apk")) {
            "base.apk"
        } else {
            withoutExtractPrefix.ifBlank { clean }
        }
    }

    fun runShellCommand(
        command: String,
        forceLegacy: Boolean = false,
        redirect: ShellRedirect? = null
    ): Boolean {
        if (!isConnected) return false
        cancelled = false

        val cleanCommand = command.trim()
        if (cleanCommand.isBlank()) {
            // An interactive shell has no single stdout to save.
            return redirect == null && startInteractiveShell()
        }
        if (redirect != null) return runShellCommandToFile(cleanCommand, forceLegacy, redirect)

        return runShellCommandForResult(cleanCommand, logOutput = true, forceLegacy = forceLegacy, allowCommandSilence = true).success
    }

    private fun runShellCommandToFile(command: String, forceLegacy: Boolean, redirect: ShellRedirect): Boolean {
        val startedNs = System.nanoTime()
        val result = runShellCommandForResult(
            command, logOutput = true, forceLegacy = forceLegacy, redirect = redirect, allowCommandSilence = true
        )
        return publishShellRedirect(redirect, result, (System.nanoTime() - startedNs) / 1_000_000L)
    }

    /** Saves the captured stdout once, after the command ended, stopped or was interrupted. */
    private fun publishShellRedirect(redirect: ShellRedirect, result: ShellResult, elapsedMs: Long): Boolean {
        val raw = result.rawStdoutFile
        if (raw == null || !raw.isFile) {
            onLog("❌ Output could not be captured, so nothing was saved to ${redirect.target.absolutePath}")
            return false
        }
        // Reader EOF and user Stop both halt loops, but only explicit Stop may
        // publish captured bytes over the requested file or count as success.
        val end = AdbShellRedirectPolicy.endOf(result.success, stoppedByUser, result.exitCode)
        val bytes = raw.length()
        if (!AdbShellRedirectPolicy.shouldPublish(end, bytes)) {
            onLog(AdbShellRedirectPolicy.skippedLine(end, redirect.target, result.exitCode))
            return AdbShellRedirectPolicy.succeeded(end)
        }
        // Preserve the original destination on failures, including partial reads.
        // An intentional Stop still saves a streaming capture such as logcat.
        return try {
            val destination = AdbShellRedirectPublisher.destination(redirect.target, end)
            val append = destination == redirect.target && redirect.append
            val saved = AdbShellRedirectPublisher.publish(
                raw, destination, append,
                availableSpace = { android.os.StatFs(it.absolutePath).availableBytes }
            )
            onLog(AdbShellRedirectPolicy.savedLine(
                end, destination, append,
                saved.copiedBytes, saved.targetBytes, elapsedMs, result.exitCode
            ))
            AdbShellRedirectPolicy.succeeded(end)
        } catch (error: LocalFileCopy.NotEnoughSpace) {
            onLog(AdbShellRedirectPolicy.saveFailedLine(
                redirect.target, AdbShellRedirectPolicy.notEnoughSpaceReason(error.required, error.available)
            ))
            onLog(AdbShellRedirectPolicy.rawKeptLine(raw))
            false
        } catch (error: Exception) {
            onLog(AdbShellRedirectPolicy.saveFailedLine(
                redirect.target, error.message ?: error.javaClass.simpleName
            ))
            onLog(AdbShellRedirectPolicy.rawKeptLine(raw))
            false
        }
    }

    /** Counts redirected stdout and reports it at a calm pace. */
    private inner class RedirectProgress(redirect: ShellRedirect) {
        private val name = redirect.target.name
        private val startedMs = System.nanoTime() / 1_000_000L
        private val meter = AdbShellRedirectPolicy.ProgressMeter(startedMs)
        private var bytes = 0L

        fun accept(count: Int) {
            bytes += count
            val nowMs = System.nanoTime() / 1_000_000L
            val tick = meter.tick(nowMs)
            if (tick.ui) onProgress(-1, AdbShellRedirectPolicy.progressDetail(bytes, nowMs - startedMs))
            if (tick.log) onLog(AdbShellRedirectPolicy.progressLine(name, bytes, nowMs - startedMs))
            if (tick.hint) onLog(AdbShellRedirectPolicy.hintLine())
        }
    }

    /** Only the stream owner writes. Intermediate IME animation sizes can be discarded. */
    internal fun resizeInteractiveShell(owner: Any, rows: Int, columns: Int, width: Int, height: Int) {
        if (rows !in 1..65535 || columns !in 1..65535 || width !in 1..65535 || height !in 1..65535) return
        synchronized(interactiveShellLock) {
            val session = interactiveShellSession ?: return
            if (session !== owner || session.stopRequested || !session.shellV2) return
            session.window = "${rows}x$columns,${width}x$height\u0000"
        }
    }

    private fun currentShellWindow(): String? = synchronized(interactiveShellLock) {
        interactiveShellSession?.window
    }

    // Only the interactive consumer polls the dispatcher more frequently.
    // Keep direct transport timeouts and all WRTE acknowledgement budgets unchanged.
    private fun interactiveWaitMs() = if (packetDispatcher == null) 250 else 16

    fun sendInteractiveShellBytes(payload: ByteArray): Boolean =
        if (payload.isEmpty()) true else queueInteractiveShellBytes(payload)

    fun sendInteractiveShellInput(line: String): Boolean {
        val payload = (line + "\n").toByteArray(Charsets.UTF_8)
        val accepted = sendInteractiveShellBytes(payload)
        if (accepted) onLog("adb-shell$ ${line.trimEnd()}")
        return accepted
    }

    fun sendInteractiveShellInterrupt(): Boolean {
        val accepted = queueInteractiveShellBytes(byteArrayOf(0x03))
        if (accepted) onLog("adb-shell: SIGINT / Ctrl+C")
        return accepted
    }

    fun sendInteractiveShellEof(): Boolean {
        val accepted = queueInteractiveShellBytes(byteArrayOf(0x04))
        if (accepted) onLog("adb-shell: EOF / Ctrl+D")
        return accepted
    }

    private fun queueInteractiveShellBytes(payload: ByteArray): Boolean {
        return synchronized(interactiveShellLock) {
            val session = interactiveShellSession ?: return false
            if (session.stopRequested || session.stdinQueue.size >= 256 || payload.size > 32768) return false
            session.stdinQueue.add(payload)
            true
        }
    }

    fun stopInteractiveShell(): Boolean {
        synchronized(interactiveShellLock) {
            val session = interactiveShellSession ?: return false
            session.stopRequested = true
            session.stdinQueue.clear()
            // The owner closes this ADB stream in finally. Do not send Enter or
            // an EOF to a foreground program that might consume a partial line.
            synchronized(transferGate) {
                if (!shuttingDown && !transferGate.cancelled && transportFailureCode == null) stoppedByUser = true
                cancelled = true
            }
        }
        onLog("⏹ Interactive adb shell close requested")
        return true
    }

    private fun startInteractiveShell(): Boolean {
        if (!isConnected) return false
        cancelled = false

        synchronized(interactiveShellLock) {
            if (interactiveShellSession != null) {
                onLog("ℹ️ Interactive adb shell is already open. Enter commands without the adb shell prefix.")
                return true
            }
            interactiveShellSession = InteractiveShellSession(supportsShellV2)
        }

        onInteractiveChanged?.invoke(true)
        val useShellV2 = supportsShellV2
        val service = if (useShellV2) "shell,v2,pty:" else "shell:"
        onLog("=== ADB INTERACTIVE SHELL START ===")
        onLog("-> adb open: $service")
        onLog("ℹ️ ADB PTY · exit / Ctrl+C / Ctrl+D")
        val stream = try {
            openAdbStream(service, logOpen = false)
        } catch (error: Exception) {
            clearInteractiveShellSession()
            throw error
        } ?: run {
            clearInteractiveShellSession()
            return false
        }

        return try {
            if (useShellV2) runInteractiveShellV2(stream) else runInteractiveLegacyShell(stream)
        } catch (e: Exception) {
            operationError("❌ interactive adb shell error: ${e.message ?: e.javaClass.simpleName}", e)
            false
        } finally {
            closeAdbStream(stream)
            clearInteractiveShellSession()
            onLog("=== ADB INTERACTIVE SHELL CLOSED ===")
        }
    }

    private fun runInteractiveShellV2(stream: AdbStream): Boolean {
        var exitCode: Int? = null
        val stdoutDisplay = ShellOutputTextRenderer(false, onLog).apply { preview = onPtyPreview }
        val stderrDisplay = ShellOutputTextRenderer(true, onLog)
        var sentWindow: String? = null
        try {
        while (!cancelled && !stream.closed) {
            val window = currentShellWindow()
            if (window != null && window != sentWindow) {
                if (!writeShellPacket(stream, SHELL_ID_WINDOW_SIZE, window.toByteArray(Charsets.US_ASCII))) return false
                sentWindow = window
                consumeInteractiveShellV2Packets(stream, stdoutDisplay, stderrDisplay) { code -> exitCode = code }
                if (stream.closed || exitCode != null) break
            }
            drainInteractiveShellInputV2(stream, stdoutDisplay, stderrDisplay) { code -> exitCode = code }
            consumeInteractiveShellV2Packets(stream, stdoutDisplay, stderrDisplay) { code -> exitCode = code }
            if (stream.closed || exitCode != null) break

            val header = readHeader(timeoutMs = interactiveWaitMs())
            if (header == null) {
                if (!isConnected) return false
                // Publish newline-free prompts without finalizing a partially
                // received UTF-8 character.
                stdoutDisplay.flushVisibleFragment()
                stderrDisplay.flushVisibleFragment()
                continue
            }

            if (skipOtherShellStream(header, stream)) continue
            when (header.command) {
                A_WRTE -> {
                    val data = readData(header.dataLength) ?: return false
                    sendMessageInternal(A_OKAY, stream.localId, header.arg0, EMPTY_PAYLOAD)
                    if (data.isNotEmpty()) stream.pending.add(data)
                    consumeInteractiveShellV2Packets(stream, stdoutDisplay, stderrDisplay) { code -> exitCode = code }
                    if (exitCode != null) break
                }
                A_OKAY -> {
                    if (header.dataLength > 0) readData(header.dataLength)
                    stream.remoteId = header.arg0
                }
                A_CLSE -> {
                    if (header.dataLength > 0) readData(header.dataLength)
                    stream.closed = true
                    break
                }
                else -> {
                    if (header.dataLength > 0) readData(header.dataLength)
                    onDiagnostic("⚠️ interactive shell/v2: unexpected ADB packet cmd=0x${header.command.toString(16)}")
                }
            }
        }

        exitCode?.let {
            stdoutDisplay.finish()
            stderrDisplay.finish()
            onLog("=== ADB INTERACTIVE SHELL EXIT: $it ===")
        }
        if (exitCode == null && !noteReaderFailure() && !cancelled) onDiagnostic("❌ Interactive shell closed without a valid EXIT")
        return confirmedShellSuccess(exitCode)
        } finally {
            stdoutDisplay.finish()
            stderrDisplay.finish()
        }
    }

    private fun drainInteractiveShellInputV2(
        stream: AdbStream,
        stdoutDisplay: ShellOutputTextRenderer,
        stderrDisplay: ShellOutputTextRenderer,
        onExit: (Int) -> Unit
    ) {
        while (!cancelled && !stream.closed) {
            val payload = pollInteractiveShellInput() ?: break
            if (!writeInteractiveStdin(stream, payload, shellV2 = true)) {
                stream.closed = true
                break
            }
            consumeInteractiveShellV2Packets(stream, stdoutDisplay, stderrDisplay, onExit)
        }
    }

    /**
     * Large pasted input is a byte stream, not one ADB WRTE packet.
     * Keep individual WRTE frames <= peer CNXN maxdata (including shell/v2
     * framing), waiting for the existing ACK before every subsequent frame.
     */
    private fun writeInteractiveStdin(
        stream: AdbStream, payload: ByteArray, shellV2: Boolean
    ): Boolean {
        val headerBytes = if (shellV2) SHELL_PACKET_HEADER else 0
        for (slice in AdbInteractiveInputChunkPolicy.fragments(
            payload.size, peerMaxPayloadSize, headerBytes
        )) {
            if (cancelled || stream.closed) return false
            val bytes = payload.copyOfRange(slice.first, slice.last + 1)
            val sent = if (shellV2) writeShellPacket(stream, SHELL_ID_STDIN, bytes)
                else writeAdbStream(stream, bytes)
            if (!sent) return false
        }
        return !cancelled && !stream.closed
    }

    private fun consumeInteractiveShellV2Packets(
        stream: AdbStream,
        stdoutDisplay: ShellOutputTextRenderer,
        stderrDisplay: ShellOutputTextRenderer,
        onExit: (Int) -> Unit
    ) {
        while (pendingByteCount(stream) >= SHELL_PACKET_HEADER) {
            val headerRaw = peekPendingExact(stream, SHELL_PACKET_HEADER) ?: return
            val id = headerRaw[0].toInt() and 0xFF
            val length = ByteBuffer.wrap(headerRaw, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (length < 0 || length > MAX_PAYLOAD) {
                onDiagnostic("❌ interactive shell_v2: invalid length packet=$length")
                stream.closed = true
                return
            }
            if (pendingByteCount(stream) < SHELL_PACKET_HEADER + length) return
            readPendingExact(stream, SHELL_PACKET_HEADER)
            val payload = readPendingExact(stream, length) ?: EMPTY_PAYLOAD

            when (id) {
                SHELL_ID_STDOUT -> stdoutDisplay.accept(payload)
                SHELL_ID_STDERR -> stderrDisplay.accept(payload)
                SHELL_ID_EXIT -> {
                    val code = ShellV2EarlyClosePolicy.completeExitCode(length, payload)
                    if (code != null) onExit(code)
                    else onLog("❌ Interactive shell received an invalid EXIT")
                    stream.closed = true
                    return
                }
                SHELL_ID_STDIN, SHELL_ID_CLOSE_STDIN -> Unit
                else -> onDiagnostic("⚠️ interactive shell_v2: unknown packet id=$id, length=$length")
            }
        }
    }

    private fun skipOtherShellStream(header: AdbHeader, stream: AdbStream): Boolean {
        if (packetTargetsLocalStream(header, stream.localId) &&
            (header.arg0 == stream.remoteId || (header.command == A_CLSE && header.arg0 == 0))) return false
        if (header.dataLength > 0) readData(header.dataLength)
        if (header.command == A_WRTE) acknowledgeRemoteClose(header.arg1, header.arg0)
        return true
    }

    private fun runInteractiveLegacyShell(stream: AdbStream): Boolean {
        onLog("ℹ️ legacy shell: stdout/stderr and exit code are not separated")
        val display = ShellOutputTextRenderer(false, onLog).apply { preview = onPtyPreview }
        try {
        while (!cancelled && !stream.closed) {
            drainInteractiveLegacyOutput(stream, display)
            drainInteractiveLegacyInput(stream)
            drainInteractiveLegacyOutput(stream, display)

            val header = readHeader(timeoutMs = interactiveWaitMs())
            if (header == null) {
                if (!isConnected) return false
                display.flushVisibleFragment()
                continue
            }

            if (skipOtherShellStream(header, stream)) continue
            when (header.command) {
                A_WRTE -> {
                    stream.remoteId = header.arg0
                    val data = readData(header.dataLength) ?: return false
                    sendMessageInternal(A_OKAY, stream.localId, stream.remoteId, EMPTY_PAYLOAD)
                    display.accept(data)
                }
                A_OKAY -> {
                    if (header.dataLength > 0) readData(header.dataLength)
                    stream.remoteId = header.arg0
                }
                A_CLSE -> {
                    if (header.dataLength > 0) readData(header.dataLength)
                    stream.closed = true
                    return !cancelled
                }
                else -> {
                    if (header.dataLength > 0) readData(header.dataLength)
                    onDiagnostic("⚠️ interactive legacy shell: unexpected ADB packet cmd=0x${header.command.toString(16)}")
                }
            }
        }
        if (cancelled) noteReaderFailure()
        return false
        } finally {
            display.finish()
        }
    }

    private fun drainInteractiveLegacyInput(stream: AdbStream) {
        while (!cancelled && !stream.closed) {
            val payload = pollInteractiveShellInput() ?: break
            if (!writeInteractiveStdin(stream, payload, shellV2 = false)) {
                stream.closed = true
                break
            }
        }
    }

    private fun drainInteractiveLegacyOutput(stream: AdbStream, display: ShellOutputTextRenderer) {
        while (stream.pending.isNotEmpty()) {
            val remaining = pendingByteCount(stream)
            val data = readPendingExact(stream, remaining) ?: return
            display.accept(data)
        }
    }

    private fun pollInteractiveShellInput(): ByteArray? = synchronized(interactiveShellLock) {
        val session = interactiveShellSession ?: return@synchronized null
        if (session.stopRequested || session.stdinQueue.isEmpty()) null else session.stdinQueue.removeFirst()
    }

    private fun clearInteractiveShellSession() {
        synchronized(interactiveShellLock) { interactiveShellSession = null }
        onInteractiveChanged?.invoke(false)
    }

    data class CapturedShellResult(
        val stdout: String,
        val stderr: String,
        val exitCode: Int?,
        val success: Boolean
    ) {
        fun combinedOutput(): String = listOf(stdout, stderr).filter { it.isNotBlank() }.joinToString("\n")
    }

    fun captureShellCommand(command: String, readBudgetMs: Int? = null): CapturedShellResult {
        if (!isConnected) return CapturedShellResult("", "", null, false)
        cancelled = false
        val previousDeadline = captureReadDeadlineNs
        captureReadDeadlineNs = readBudgetMs?.let { System.nanoTime() + it * 1_000_000L }
        return try {
            val result = runShellCommandForResult(command, logOutput = false)
            CapturedShellResult(result.stdout, result.stderr, result.exitCode, result.success)
        } finally {
            captureReadDeadlineNs = previousDeadline
        }
    }

    /** Read-only checkpoint. A changing/unreadable log gives no usable boundary. */
    fun captureRecoveryLogBoundary(): RecoveryLogBoundary? {
        if (!isConnected || peerMode != PeerMode.RECOVERY) return null
        val result = captureShellCommand("""
            boot=${'$'}(cat /proc/sys/kernel/random/boot_id) || exit 1
            before=${'$'}(wc -c < /tmp/recovery.log) || exit 1
            digest=${'$'}(sha256sum /tmp/recovery.log) || exit 1
            after=${'$'}(wc -c < /tmp/recovery.log) || exit 1
            [ "${'$'}before" = "${'$'}after" ] || exit 1
            printf '%s\n%s\n%s\n' "${'$'}boot" "${'$'}before" "${'$'}digest"
        """.trimIndent())
        val lines = result.stdout.trim().lines()
        if (!result.success || lines.size != 3) return null
        return RecoveryLogBoundary.parse(lines[0], lines[1], lines[2])
    }

    fun inspectRecoveryInstallResult(boundary: RecoveryLogBoundary?): RecoveryInstallVerifier.Result {
        fun unknown(message: String) = RecoveryInstallVerifier.Result(RecoveryInstallVerifier.Verdict.UNKNOWN, message)
        if (!isConnected || peerMode != PeerMode.RECOVERY) {
            return unknown("ADB Recovery is not ready to verify the install result yet")
        }
        if (boundary == null) {
            return unknown("No Recovery log boundary for this attempt; check the result on the device")
        }
        // Verify the unchanged prefix and boot before reading only the new bytes.
        // Archived last_log / last_install can never prove the current attempt.
        val result = captureShellCommand("""
            cat /proc/sys/kernel/random/boot_id || exit 1
            head -c ${boundary.byteCount} /tmp/recovery.log | sha256sum
            tail -c +${boundary.byteCount + 1L} /tmp/recovery.log | head -c ${MAX_RECOVERY_INSTALL_LOG_CHARS + 1}
        """.trimIndent())
        val lines = result.stdout.split('\n', limit = 3)
        if (!result.success || lines.size < 3 ||
            !boundary.matches(lines[0].trim(), lines[1].trim().substringBefore(' '))) {
            return unknown("Recovery boot or log changed; this attempt cannot be verified")
        }
        val appended = lines[2]
        if (appended.toByteArray(Charsets.UTF_8).size > MAX_RECOVERY_INSTALL_LOG_CHARS) {
            return unknown("New Recovery log exceeds the verification window; result remains unconfirmed")
        }
        // Detect rotation/truncation during the read as well as before it.
        val after = captureShellCommand("""
            cat /proc/sys/kernel/random/boot_id || exit 1
            head -c ${boundary.byteCount} /tmp/recovery.log | sha256sum
        """.trimIndent())
        val afterLines = after.stdout.trim().lines()
        if (!after.success || afterLines.size != 2 ||
            !boundary.matches(afterLines[0].trim(), afterLines[1].trim().substringBefore(' '))) {
            return unknown("Recovery log changed while reading the result")
        }
        return RecoveryInstallVerifier.evaluateCurrentAttempt(appended)
    }

    private data class ShellResult(
        val stdout: String,
        val stderr: String,
        val exitCode: Int?,
        val success: Boolean,
        val rawStdoutFile: File? = null
    ) {
        fun combinedOutput(): String = listOf(stdout, stderr).filter { it.isNotBlank() }.joinToString("\n")
    }

    private fun runShellCommandForResult(
        command: String,
        logOutput: Boolean = true,
        forceLegacy: Boolean = false,
        captureOutput: Boolean = !logOutput,
        redirect: ShellRedirect? = null,
        allowCommandSilence: Boolean = false
    ): ShellResult {
        val cleanCommand = command.trim()
        return if (!forceLegacy && supportsShellV2) {
            runShellV2ForResult(cleanCommand, logOutput, captureOutput, redirect, allowCommandSilence)
        } else {
            if (logOutput) onLog("ℹ️ adb shell legacy: exit code is unavailable on this device/mode")
            runLegacyShellForResult(cleanCommand, logOutput, captureOutput, redirect, allowCommandSilence)
        }
    }

    private fun newShellRecord(mode: String, command: String): AdbShellOutputRecord? =
        try {
            AdbShellOutputRecord(rawShellLogsDir, mode, command)
        } catch (error: Exception) {
            onLog("❌ ADB shell: cannot preserve raw output: ${error.message ?: error.javaClass.simpleName}")
            null
        }

    private fun runShellV2ForResult(
        command: String,
        logOutput: Boolean,
        captureOutput: Boolean,
        redirect: ShellRedirect? = null,
        allowCommandSilence: Boolean = false
    ): ShellResult {
        val service = "shell,v2,raw:$command"
        if (logOutput) onLog("-> adb shell/v2: $command")
        val stream = openAdbStream(service, logOpen = false) ?: run {
            // OPEN carries the command itself. An absent ACK does not prove it never ran.
            if (logOutput && !stoppedByUser) {
                val detail = "❌ ADB shell outcome unknown. Command was not retried."
                if (operationReceipt.get()?.streamIssue != null || noteReaderFailure()) onDiagnostic(detail) else onLog(detail)
            }
            return ShellResult("", "", null, false)
        }

        val record = newShellRecord("shell_v2", command) ?: run {
            closeAdbStream(stream)
            return ShellResult("", "", null, false)
        }
        if (logOutput) onLog("ℹ️ Raw ADB shell stdout/stderr: ${record.stdoutFile.absolutePath} / ${record.stderrFile.absolutePath}")
        if (redirect != null) onLog(AdbShellRedirectPolicy.startLine(redirect.target, redirect.append))
        val redirectProgress = redirect?.let { RedirectProgress(it) }
        var exitCode: Int? = null
        // Packet boundaries do not align with UTF-8 code points or text lines.
        // Raw binary evidence is written independently of these display views.
        // A redirected stdout goes to the file instead; stderr still shows here.
        val stdoutDisplay = if (logOutput && redirect == null) ShellOutputTextRenderer(false, onLog) else null
        val stderrDisplay = if (logOutput) ShellOutputTextRenderer(true, onLog) else null
        fun result(success: Boolean): ShellResult {
            stdoutDisplay?.finish()
            stderrDisplay?.finish()
            // Emit the exit line after the final unterminated stdout/stderr
            // fragment, never ahead of text still buffered in the decoder.
            if (logOutput && exitCode != null) {
                if (exitCode != 0) operationReceipt.get()?.let {
                    it.failure = null
                    it.streamIssue = null
                }
                onLog("=== ADB SHELL EXIT: $exitCode ===")
            }
            val (stdout, stderr) = record.finish(exitCode, success, captureOutput)
            return ShellResult(stdout, stderr, exitCode, success, record.stdoutFile)
        }
        try {
            // Close stdin for one-shot shell/v2 commands.
            val stdinCloseAcked = writeShellPacket(
                stream, SHELL_ID_CLOSE_STDIN, EMPTY_PAYLOAD, allowBufferedEarlyClose = true
            )
            if (!ShellV2EarlyClosePolicy.mayDrainAfterCloseStdin(
                    stdinCloseAcked, stream.closed, pendingByteCount(stream), cancelled
                )) {
                return result(false)
            }
            if (!stdinCloseAcked && logOutput) {
                onLog("ℹ️ shell_v2: peer closed during CLOSE_STDIN; decoding already buffered response (no retry)")
            }

            // The peer can close after sending the complete reply but before
            // ACKing CLOSE_STDIN. Drain *only* bytes received for this local
            // stream. A truncated/malformed EXIT never counts as success.
            while (!cancelled && (!stream.closed || pendingByteCount(stream) > 0)) {
                val header = readShellPacketHeader(stream, allowIdle = allowCommandSilence)
                if (header == null) {
                    if (stream.partialFrame || (stream.closed && pendingByteCount(stream) > 0)) {
                        onDiagnostic("❌ shell_v2: incomplete buffered frame after peer close")
                        return result(false)
                    }
                    break
                }
                when (header.id) {
                    SHELL_ID_STDOUT -> {
                        val data = readAdbStreamExact(stream, header.length) ?: return result(false)
                        record.writeStdout(data)
                        stdoutDisplay?.accept(data)
                        redirectProgress?.accept(data.size)
                    }
                    SHELL_ID_STDERR -> {
                        val data = readAdbStreamExact(stream, header.length) ?: return result(false)
                        record.writeStderr(data)
                        stderrDisplay?.accept(data)
                    }
                    SHELL_ID_EXIT -> {
                        val data = readAdbStreamExact(stream, header.length) ?: return result(false)
                        exitCode = ShellV2EarlyClosePolicy.completeExitCode(header.length, data)
                            ?: run {
                                onDiagnostic("❌ shell_v2: invalid EXIT payload length=${header.length}")
                                return result(false)
                            }
                        // Exit success requires the real explicit one-byte code.
                    }
                    SHELL_ID_STDIN, SHELL_ID_CLOSE_STDIN -> {
                        if (header.length > 0 && readAdbStreamExact(stream, header.length) == null) {
                            return result(false)
                        }
                    }
                    else -> {
                        if (header.length > 0 && readAdbStreamExact(stream, header.length) == null) {
                            return result(false)
                        }
                        if (logOutput) onDiagnostic("⚠️ shell_v2: unknown packet id=${header.id}, length=${header.length}")
                    }
                }
            }
            if (exitCode == null && logOutput) {
                noteReaderFailure()
                onDiagnostic("⚠️ shell_v2 finished without an exit packet")
            }
            return result(confirmedShellSuccess(exitCode))
        } catch (error: Exception) {
            operationError("❌ ADB shell/v2 failure or evidence storage error: ${error.message ?: error.javaClass.simpleName}", error)
            return try {
                result(false)
            } catch (persistError: Exception) {
                onLog("❌ ADB shell/v2 raw evidence incomplete: ${persistError.message ?: persistError.javaClass.simpleName}")
                ShellResult("", "", exitCode, false)
            }
        } finally {
            runCatching { record.close() }.onFailure {
                onLog("❌ ADB shell/v2 raw evidence close failed: ${it.message ?: it.javaClass.simpleName}")
            }
            closeAdbStream(stream)
        }
    }

    private fun runLegacyShellForResult(
        command: String,
        logOutput: Boolean,
        captureOutput: Boolean,
        redirect: ShellRedirect? = null,
        allowCommandSilence: Boolean = false
    ): ShellResult {
        if (logOutput) onLog("-> adb shell: $command")
        val stream = openAdbStream("shell:$command", logOpen = false)
            ?: return ShellResult("", "", null, false)
        val record = newShellRecord("shell_legacy", command) ?: run {
            closeAdbStream(stream)
            return ShellResult("", "", null, false)
        }
        if (logOutput) onLog("ℹ️ Raw ADB shell stdout: ${record.stdoutFile.absolutePath}")
        if (redirect != null) {
            onLog(AdbShellRedirectPolicy.startLine(redirect.target, redirect.append))
            onLog(AdbShellRedirectPolicy.legacyShellNote())
        }
        val redirectProgress = redirect?.let { RedirectProgress(it) }
        val stdoutDisplay = if (logOutput && redirect == null) ShellOutputTextRenderer(false, onLog) else null
        fun result(success: Boolean): ShellResult {
            stdoutDisplay?.finish()
            val (stdout, stderr) = record.finish(null, success, captureOutput)
            return ShellResult(stdout, stderr, null, success, record.stdoutFile)
        }
        try {
            while (!cancelled && !stream.closed) {
                val header = readCommandHeader(allowCommandSilence) ?: run {
                    if (!stoppedByUser) {
                        noteReaderFailure()
                        onDiagnostic("❌ Legacy ADB shell lost its reply before close")
                    }
                    return result(false)
                }
                if (skipOtherShellStream(header, stream)) continue
                when (header.command) {
                    A_WRTE -> {
                        stream.remoteId = header.arg0
                        val data = readData(header.dataLength) ?: return result(false)
                        sendMessageInternal(A_OKAY, stream.localId, stream.remoteId, EMPTY_PAYLOAD)
                        record.writeStdout(data)
                        stdoutDisplay?.accept(data)
                        redirectProgress?.accept(data.size)
                    }
                    A_OKAY -> {
                        if (header.dataLength > 0) readData(header.dataLength)
                        stream.remoteId = header.arg0
                    }
                    A_CLSE -> {
                        if (header.dataLength > 0) readData(header.dataLength)
                        stream.closed = true
                        return result(true)
                    }
                    else -> {
                        if (header.dataLength > 0) readData(header.dataLength)
                        if (logOutput) onDiagnostic("⚠️ legacy shell: unexpected packet cmd=0x${header.command.toString(16)}")
                    }
                }
            }
            if (cancelled) noteReaderFailure()
            return result(false)
        } catch (error: Exception) {
            operationError("❌ ADB legacy shell failure or evidence storage error: ${error.message ?: error.javaClass.simpleName}", error)
            return try {
                result(false)
            } catch (persistError: Exception) {
                onLog("❌ ADB legacy shell raw evidence incomplete: ${persistError.message ?: persistError.javaClass.simpleName}")
                ShellResult("", "", null, false)
            }
        } finally {
            runCatching { record.close() }.onFailure {
                onLog("❌ ADB legacy shell raw evidence close failed: ${it.message ?: it.javaClass.simpleName}")
            }
            closeAdbStream(stream)
        }
    }

    private class InteractiveShellSession(val shellV2: Boolean) {
        var window: String? = null
        val stdinQueue: ArrayDeque<ByteArray> = ArrayDeque()
        var stopRequested: Boolean = false
    }

    private data class AdbStream(
        val localId: Int,
        var remoteId: Int,
        val pending: ArrayDeque<ByteArray> = ArrayDeque(),
        var pendingOffset: Int = 0,
        var closed: Boolean = false,
        var closeSent: Boolean = false,
        var partialFrame: Boolean = false
    )

    private data class ShellPacketHeader(val id: Int, val length: Int)

    private data class SyncHeader(val id: String, val value: Int)

    private data class SyncStat(
        val mode: Int,
        val size: Long,
        val mtime: Long,
        val isDirectory: Boolean,
        val isRegularFile: Boolean
    ) {
        val exists: Boolean get() = mode != 0
    }

    private data class ExtractedArchiveApk(
        val file: File,
        val entryName: String
    )

    private data class ExtractedArchiveObb(
        val file: File,
        val entryName: String,
        val packageNameFromPath: String?
    )

    private data class PackageArchiveContents(
        val apks: List<ExtractedArchiveApk>,
        val obbs: List<ExtractedArchiveObb>,
        val manifestPackageName: String?
    )

    private fun allocateStreamId(): Int? = synchronized(transferGate) {
        if (cancelled || !isConnected) {
            noteReaderFailure()
            return@synchronized null
        }
        // At capacity, no safe new streams on this non-responding session.
        if (openWithoutRemoteId.size >= 256) {
            onLog("❌ Too many unacknowledged ADB opens; reconnect this device")
            return@synchronized null
        }
        nextLocalId++
    }

    private fun rememberUnacknowledgedOpen(localId: Int) { openWithoutRemoteId.add(localId) }

    private fun openAdbStream(service: String, logOpen: Boolean = true): AdbStream? =
        openMeasuredStream(service, logOpen, null)

    private fun openMeasuredStream(service: String, logOpen: Boolean, probe: AdbPullProbe?): AdbStream? {
        clearExpectedRebootDisconnect()
        // Discard the result of earlier optional probes as a new service begins.
        operationReceipt.get()?.streamIssue = null
        val localId = allocateStreamId() ?: return null
        // Reader may complete the first WRTE before the consumer takes even the OPEN's OKAY.
        // Set attribution before the peer can see our OPEN; never count from another stream.
        if (probe != null) probe.localId = localId
        if (logOpen) onLog("-> adb open: $service")
        sendMessageInternal(A_OPEN, localId, 0, "$service\u0000".toByteArray(Charsets.UTF_8))

        while (!cancelled) {
            val header = readHeader(timeoutMs = 10_000) ?: run {
                noteStreamIssue(StreamIssue.NO_ACK)
                rememberUnacknowledgedOpen(localId)
                if (!cancelled) onDiagnostic("❌ ADB stream did not respond: $service")
                return null
            }
            when (header.command) {
                A_OKAY -> {
                    if (header.dataLength > 0) readData(header.dataLength)
                    if (!packetTargetsLocalStream(header, localId)) {
                        onDiagnostic("ℹ️ ADB open: ignored stale OKAY for local=${header.arg1}, expected local=$localId")
                        continue
                    }
                    return AdbStream(localId, header.arg0)
                }
                A_CLSE -> {
                    if (header.dataLength > 0) readData(header.dataLength)
                    if (!packetTargetsLocalStream(header, localId)) {
                        acknowledgeRemoteClose(header.arg1, header.arg0)
                        onDiagnostic("ℹ️ ADB open: ignored stale CLSE local=${header.arg1}, remote=${header.arg0}, expected local=$localId, generation=${dispatcherGeneration.get()}")
                        continue
                    }
                    acknowledgeRemoteClose(localId, header.arg0)
                    noteStreamIssue(StreamIssue.PEER_CLOSED)
                    onDiagnostic("❌ ADB stream closed by the device: $service")
                    return null
                }
                A_WRTE -> {
                    val data = readData(header.dataLength)
                    if (!packetTargetsLocalStream(header, localId)) {
                        acknowledgeRemoteClose(header.arg1, header.arg0)
                        onDiagnostic("ℹ️ ADB open: ignored stale WRTE for local=${header.arg1}, expected local=$localId")
                        continue
                    }
                    sendMessageInternal(A_OKAY, localId, header.arg0, EMPTY_PAYLOAD)
                    if (data != null && data.isNotEmpty()) logServiceOutput(data)
                }
                else -> {
                    if (header.dataLength > 0) readData(header.dataLength)
                    onDiagnostic("⚠️ Unexpected ADB packet while opening: cmd=0x${header.command.toString(16)}")
                }
            }
        }
        rememberUnacknowledgedOpen(localId)
        return null
    }

    private fun packetTargetsLocalStream(header: AdbHeader, localId: Int): Boolean = header.arg1 == localId

    private fun acknowledgeRemoteClose(localId: Int, remoteId: Int) {
        if (localId <= 0 || remoteId <= 0) return
        runCatching { sendMessageInternal(A_CLSE, localId, remoteId, EMPTY_PAYLOAD) }
    }

    private fun closeAdbStream(stream: AdbStream) {
        if (stream.closeSent) {
            stream.closed = true
            return
        }
        runCatching {
            sendMessageInternal(A_CLSE, stream.localId, stream.remoteId, EMPTY_PAYLOAD)
            stream.closeSent = true
        }.onFailure { error ->
            // Transport может уже исчезнуть; локально stream всё равно закрывается ниже.
            onDiagnostic("ℹ️ ADB stream close packet was not sent (local=${stream.localId}, remote=${stream.remoteId}):\n${error.stackTraceToString()}")
        }
        stream.closed = true
    }

    /**
     * ADB CNXN peer maxdata limits each A_WRTE, not the logical SYNC file
     * frame. A single 64-KiB SYNC DATA record can span many 4-KiB A_WRTEs.
     * Preserve the byte stream intact and wait for the ACK of every WRTE.
     */
    private fun writeAdbStream(
        stream: AdbStream, payload: ByteArray, allowBufferedEarlyClose: Boolean = false
    ): Boolean {
        if (stream.closed || cancelled) return false
        if (payload.size <= peerMaxPayloadSize) {
            return writeAdbStreamChunk(stream, payload, allowBufferedEarlyClose)
        }
        for (slice in AdbInteractiveInputChunkPolicy.fragments(
            payload.size, peerMaxPayloadSize, framingBytes = 0
        )) {
            if (stream.closed || cancelled) return false
            if (!writeAdbStreamChunk(
                    stream, payload.copyOfRange(slice.first, slice.last + 1), allowBufferedEarlyClose
                )) {
                return false
            }
        }
        return true
    }

    private fun acknowledgeIncomingWrite(localId: Int, remoteId: Int) {
        val probe = activePullProbe?.takeIf { it.localId == localId }
        val started = if (probe != null) System.nanoTime() else 0L
        sendMessageInternal(A_OKAY, localId, remoteId, EMPTY_PAYLOAD)
        if (probe != null) {
            probe.acks++
            probe.ackNs += System.nanoTime() - started
        }
    }

    private fun writeAdbStreamChunk(
        stream: AdbStream, payload: ByteArray, allowBufferedEarlyClose: Boolean
    ): Boolean {
        if (stream.closed || cancelled) return false
        sendMessageInternal(A_WRTE, stream.localId, stream.remoteId, payload)
        while (!cancelled) {
            val header = readHeader(timeoutMs = 10_000) ?: break
            when (header.command) {
                A_OKAY -> {
                    if (header.dataLength > 0) readData(header.dataLength)
                    if (!packetTargetsLocalStream(header, stream.localId)) continue
                    stream.remoteId = header.arg0
                    return true
                }
                A_WRTE -> {
                    val data = readData(header.dataLength)
                    if (!packetTargetsLocalStream(header, stream.localId)) {
                        acknowledgeRemoteClose(header.arg1, header.arg0)
                        continue
                    }
                    acknowledgeIncomingWrite(stream.localId, header.arg0)
                    if (data != null && data.isNotEmpty()) stream.pending.add(data)
                }
                A_CLSE -> {
                    if (header.dataLength > 0) readData(header.dataLength)
                    if (!packetTargetsLocalStream(header, stream.localId)) {
                        acknowledgeRemoteClose(header.arg1, header.arg0)
                        continue
                    }
                    val expectedRemote = stream.remoteId
                    stream.remoteId = header.arg0
                    closeAdbStream(stream)
                    // Only a one-shot shell/v2 CLOSE_STDIN caller may recover
                    // by decoding its same-channel buffered response. All
                    // other writes still fail; no command is ever retried.
                    val buffered = pendingByteCount(stream)
                    val canInspect = allowBufferedEarlyClose && buffered > 0
                    val symbol = if (canInspect) "ℹ️" else "❌"
                    if (!canInspect) noteStreamIssue(StreamIssue.PEER_CLOSED)
                    onDiagnostic("$symbol ADB stream closed during write local=${stream.localId}, " +
                        "expectedRemote=$expectedRemote, receivedRemote=${header.arg0}, " +
                        "payloadBytes=${payload.size}, bufferedResponseBytes=$buffered, " +
                        "dispatcherGeneration=${dispatcherGeneration.get()}, transportConnected=$isConnected")
                    return false
                }
                else -> {
                    if (header.dataLength > 0) readData(header.dataLength)
                    onDiagnostic("⚠️ ADB stream: unexpected packet cmd=0x${header.command.toString(16)}")
                }
            }
        }
        if (!stoppedByUser) {
            noteStreamIssue(StreamIssue.NO_ACK)
            onDiagnostic("❌ ADB stream: no ACK for WRTE local=${stream.localId}, remote=${stream.remoteId}, bytes=${payload.size}, pending=${pendingByteCount(stream)}, generation=${dispatcherGeneration.get()}")
        }
        return false
    }

    private fun readAdbStreamExact(stream: AdbStream, length: Int, allowIdleBeforeFrame: Boolean = false): ByteArray? {
        if (length < 0 || length > MAX_PAYLOAD * 16) return null
        val out = ByteArray(length)
        var cursor = 0
        if (!readAdbStreamSegments(stream, length, allowIdleBeforeFrame) { data, off, count ->
            System.arraycopy(data, off, out, cursor, count)
            cursor += count
        }) return null
        return out
    }

    private fun readAdbStreamSegments(stream: AdbStream, length: Int, allowIdleBeforeFrame: Boolean = false,
                                      accept: (ByteArray, Int, Int) -> Unit): Boolean {
        var written = 0

        fun incomplete(): Boolean {
            if (written != 0) stream.partialFrame = true
            return false
        }
        while (written < length) {
            while (stream.pending.isNotEmpty() && written < length) {
                val first = stream.pending.first()
                val available = first.size - stream.pendingOffset
                val copy = minOf(available, length - written)
                accept(first, stream.pendingOffset, copy)
                stream.pendingOffset += copy
                written += copy
                if (stream.pendingOffset >= first.size) {
                    stream.pending.removeFirst()
                    stream.pendingOffset = 0
                }
            }
            if (written >= length) break
            if (stream.closed || cancelled) return incomplete()

            val header = readCommandHeader(allowIdleBeforeFrame && written == 0) ?: run {
                if (!cancelled && isConnected) {
                    noteStreamIssue(StreamIssue.READ_TIMEOUT)
                    onDiagnostic("❌ ADB stream: data read timeout")
                }
                return incomplete()
            }
            when (header.command) {
                A_WRTE -> {
                    val data = readData(header.dataLength) ?: return incomplete()
                    if (!packetTargetsLocalStream(header, stream.localId)) {
                        acknowledgeRemoteClose(header.arg1, header.arg0)
                        continue
                    }
                    acknowledgeIncomingWrite(stream.localId, header.arg0)
                    if (data.isNotEmpty()) stream.pending.add(data)
                }
                A_OKAY -> {
                    if (header.dataLength > 0) readData(header.dataLength)
                    if (!packetTargetsLocalStream(header, stream.localId)) continue
                    stream.remoteId = header.arg0
                }
                A_CLSE -> {
                    if (header.dataLength > 0) readData(header.dataLength)
                    if (!packetTargetsLocalStream(header, stream.localId)) {
                        acknowledgeRemoteClose(header.arg1, header.arg0)
                        continue
                    }
                    stream.remoteId = header.arg0
                    closeAdbStream(stream)
                    return incomplete()
                }
                else -> {
                    if (header.dataLength > 0) readData(header.dataLength)
                    onDiagnostic("⚠️ ADB stream: unexpected packet cmd=0x${header.command.toString(16)}")
                }
            }
        }
        return true
    }

    private fun pendingByteCount(stream: AdbStream): Int {
        var total = 0
        stream.pending.forEachIndexed { index, bytes ->
            total += if (index == 0) bytes.size - stream.pendingOffset else bytes.size
        }
        return total.coerceAtLeast(0)
    }

    private fun readPendingExact(stream: AdbStream, length: Int): ByteArray? {
        if (length < 0 || pendingByteCount(stream) < length) return null
        val out = ByteArray(length)
        var written = 0
        while (written < length) {
            val first = stream.pending.firstOrNull() ?: return null
            val available = first.size - stream.pendingOffset
            val copy = minOf(available, length - written)
            System.arraycopy(first, stream.pendingOffset, out, written, copy)
            stream.pendingOffset += copy
            written += copy
            if (stream.pendingOffset >= first.size) {
                stream.pending.removeFirst()
                stream.pendingOffset = 0
            }
        }
        return out
    }

    private fun peekPendingExact(stream: AdbStream, length: Int): ByteArray? {
        if (length < 0 || pendingByteCount(stream) < length) return null
        val out = ByteArray(length)
        var written = 0
        var first = true
        for (bytes in stream.pending) {
            val start = if (first) stream.pendingOffset else 0
            first = false
            if (start >= bytes.size) continue
            val available = bytes.size - start
            val copy = minOf(available, length - written)
            System.arraycopy(bytes, start, out, written, copy)
            written += copy
            if (written >= length) break
        }
        return if (written == length) out else null
    }

    private fun writeShellPacket(
        stream: AdbStream, id: Int, payload: ByteArray,
        allowBufferedEarlyClose: Boolean = false
    ): Boolean {
        val packet = ByteBuffer.allocate(SHELL_PACKET_HEADER + payload.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(id.toByte())
            putInt(payload.size)
            put(payload)
        }.array()
        return writeAdbStream(stream, packet, allowBufferedEarlyClose)
    }

    // A one-shot command can be alive without stdout. Only the wait for the
    // *first byte* of a new output frame may span idle intervals. Partial frames,
    // SYNC data, ACKs and explicit caller deadlines retain their real timeouts.
    private fun readCommandHeader(allowIdle: Boolean): AdbHeader? {
        do {
            readHeader(timeoutMs = if (allowIdle) 1_000 else 30_000)?.let { return it }
        } while (allowIdle && isConnected && !cancelled && !Thread.currentThread().isInterrupted &&
            packetDispatcher?.snapshot()?.running == true &&
            captureReadDeadlineNs?.let { System.nanoTime() < it } != false)
        return null
    }

    private fun readShellPacketHeader(stream: AdbStream, allowIdle: Boolean = false): ShellPacketHeader? {
        val raw = readAdbStreamExact(stream, SHELL_PACKET_HEADER, allowIdle) ?: return null
        val id = raw[0].toInt() and 0xFF
        val length = ByteBuffer.wrap(raw, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
        if (length < 0 || length > MAX_PAYLOAD) {
            stream.partialFrame = true
            onDiagnostic("❌ shell_v2: invalid length packet=$length")
            return null
        }
        return ShellPacketHeader(id, length)
    }

    private fun writeSyncRequest(stream: AdbStream, id: String, payload: ByteArray): Boolean {
        val packet = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(id.toByteArray(Charsets.US_ASCII))
            putInt(payload.size)
            put(payload)
        }.array()
        return writeAdbStream(stream, packet)
    }

    private fun writeSyncIdAndInt(stream: AdbStream, id: String, value: Int): Boolean {
        val packet = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(id.toByteArray(Charsets.US_ASCII))
            putInt(value)
        }.array()
        return writeAdbStream(stream, packet)
    }

    private fun writeSyncData(stream: AdbStream, id: String, data: ByteArray, length: Int): Boolean {
        val packet = ByteBuffer.allocate(8 + length).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(id.toByteArray(Charsets.US_ASCII))
            putInt(length)
            put(data, 0, length)
        }.array()
        return writeAdbStream(stream, packet)
    }

    private fun readSyncHeader(stream: AdbStream): SyncHeader? {
        val raw = readAdbStreamExact(stream, 8) ?: return null
        val id = String(raw, 0, 4, Charsets.US_ASCII)
        val value = ByteBuffer.wrap(raw, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
        return SyncHeader(id, value)
    }

    private fun readSyncStatus(stream: AdbStream, opName: String): Boolean {
        val header = readSyncHeader(stream) ?: return false
        return when (header.id) {
            "OKAY" -> {
                if (header.value > 0) readSyncString(stream, header.value)
                true
            }
            "FAIL" -> {
                val message = readSyncString(stream, header.value)
                onLog("❌ $opName FAIL: $message")
                false
            }
            else -> {
                onLog("❌ $opName: unexpected sync id=${header.id}")
                false
            }
        }
    }

    internal fun listDeviceFiles(path: String): List<AdbDeviceDirectory.Entry> {
        if (!isConnected || !isValidRemotePath(path)) throw IOException("ADB directory unavailable: $path")
        cancelled = false
        val stream = openAdbStream("sync:", logOpen = false)
            ?: throw IOException("Could not open ADB SYNC stream")
        val listing = try {
            if (!writeSyncRequest(stream, "LIST", path.toByteArray(Charsets.UTF_8))) {
                throw IOException("Could not request ADB directory: $path")
            }
            AdbDeviceDirectory.read { length ->
                if (cancelled) throw CancellationException("ADB directory listing cancelled")
                if (length == 0) EMPTY_PAYLOAD else readAdbStreamExact(stream, length)
            }
        } finally {
            closeAdbStream(stream)
        }
        return listing.map { entry ->
            if (cancelled) throw CancellationException("ADB directory listing cancelled")
            if (entry.isSymlink) {
                val target = statRemotePath("${AdbDeviceDirectory.child(path, entry.name)}/", logMissing = false)
                entry.copy(isDirectory = target?.isDirectory == true)
            } else entry
        }.sortedByDescending { it.isDirectory }
    }

    private val supportsStatV2 get() = "stat_v2" in deviceFeatures

    private fun statRemotePath(remotePath: String, logMissing: Boolean = true): SyncStat? {
        val cleanRemote = remotePath
        if (!isValidRemotePath(cleanRemote)) return null
        val stream = openAdbStream("sync:", logOpen = false) ?: return null
        try {
            // LST2 preserves the lstat (do not follow final link) semantics of v1 STAT.
            val statRequest = if (supportsStatV2) "LST2" else "STAT"
            if (!writeSyncRequest(stream, statRequest, cleanRemote.toByteArray(Charsets.UTF_8))) return null
            val stat = readSyncStatResponse(stream, "adb stat") ?: return null
            if (!stat.exists && logMissing) {
                onLog("❌ adb stat: remote path not found: $cleanRemote")
            } else if (stat.exists && logMissing) {
                val kind = when {
                    stat.isDirectory -> "directory"
                    stat.isRegularFile -> "file"
                    else -> "object"
                }
                onLog("ℹ️ adb stat: $kind, size=${stat.size}, mode=0${stat.mode.toString(8)}")
            }
            return stat
        } catch (e: Exception) {
            if (logMissing || e is WireFailure) operationError("❌ adb stat error: ${e.message ?: e.javaClass.simpleName}", e)
            return null
        } finally {
            closeAdbStream(stream)
        }
    }

    private fun readSyncStatResponse(stream: AdbStream, opName: String): SyncStat? {
        val idRaw = readAdbStreamExact(stream, 4) ?: return null
        val id = String(idRaw, Charsets.US_ASCII)
        return when (id) {
            "LST2" -> {
                if (!supportsStatV2) return null
                val body = readAdbStreamExact(stream, AdbSyncStatV2.BODY_BYTES) ?: return null
                val stat = AdbSyncStatV2.decode(body) ?: return null
                val type = stat.mode and SYNC_MODE_IFMT
                SyncStat(stat.mode, stat.size, stat.mtime,
                    type == SYNC_MODE_IFDIR, type == SYNC_MODE_IFREG)
            }
            "STAT" -> {
                // Refuse an ambiguous downgrade in response to a 64-bit request.
                if (supportsStatV2) return null
                val body = readAdbStreamExact(stream, 12) ?: return null
                val bb = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
                val mode = bb.int
                val size = bb.int.toLong() and 0xFFFFFFFFL
                val mtime = bb.int.toLong() and 0xFFFF_FFFFL
                val exists = mode != 0
                val type = mode and SYNC_MODE_IFMT
                SyncStat(
                    mode = mode,
                    size = size,
                    mtime = mtime,
                    isDirectory = exists && type == SYNC_MODE_IFDIR,
                    isRegularFile = exists && type == SYNC_MODE_IFREG
                )
            }
            "FAIL" -> {
                val lenRaw = readAdbStreamExact(stream, 4) ?: return null
                val length = ByteBuffer.wrap(lenRaw).order(ByteOrder.LITTLE_ENDIAN).int
                val message = readSyncString(stream, length)
                onLog("❌ $opName FAIL: $message")
                null
            }
            else -> {
                onLog("❌ $opName: unexpected sync id=$id")
                null
            }
        }
    }

    private fun ensureRemoteDirectory(remoteDir: String): Boolean {
        if (!isValidRemotePath(remoteDir)) return false
        val result = runShellCommandForResult("mkdir -p ${shellQuote(remoteDir)}", logOutput = false)
        if (!result.success) {
            onLog("❌ Could not create remote folder: $remoteDir")
            return false
        }
        return true
    }

    private fun joinRemotePath(base: String, child: String): String {
        val left = base.trimEnd('/')
        val right = child.trimStart('/')
        return when {
            left.isBlank() -> "/$right"
            right.isBlank() -> left
            else -> "$left/$right"
        }
    }

    private fun readSyncString(stream: AdbStream, length: Int): String {
        if (length <= 0) return ""
        if (length > SYNC_MAX_STRING) return "message too long ($length bytes)"
        return readAdbStreamExact(stream, length)?.toString(Charsets.UTF_8).orEmpty()
    }

    private fun isValidRemotePath(path: String): Boolean {
        return path.isNotBlank() && !path.contains('\u0000')
    }

    private fun shellQuote(value: String): String {
        return "'" + value.replace("'", "'\\''") + "'"
    }

    private fun clearExpectedRebootDisconnect() = synchronized(rebootOpenLock) {
        expectedRebootDisconnectUntilNs = null
    }

    private fun currentServiceTerminalSignal(): AdbServiceCompletionPolicy.TerminalSignal {
        val dispatcherFailure = (packetDispatcher?.snapshot() ?: lastDispatcherSnapshot)
            ?.lastFailureCode
        return AdbServiceCompletionPolicy.terminalSignalForFailure(
            dispatcherFailure
                ?.takeUnless { it == AdbPacketDispatcher.FailureCode.NONE }
                ?: directReadFailureCode
        ) ?: if (!isConnected) {
            AdbServiceCompletionPolicy.TerminalSignal.TRANSPORT_CLOSED
        } else {
            AdbServiceCompletionPolicy.TerminalSignal.HEADER_TIMEOUT
        }
    }

    private fun currentServiceFailureDetail(): String {
        val snapshot = packetDispatcher?.snapshot() ?: lastDispatcherSnapshot
        val code = snapshot?.lastFailureCode ?: directReadFailureCode
        val message = snapshot?.lastFailureMessage ?: directReadFailureMessage
        return buildString {
            append(code?.name ?: "UNKNOWN")
            message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
        }
    }

    fun runService(service: String): Boolean {
        if (!isConnected) return false
        cancelled = false

        val normalizedService = service.trim()
        // A new explicit service supersedes any short reboot-disconnect grace
        // left by the previous one-way command.
        clearExpectedRebootDisconnect()
        if (normalizedService.isBlank()) {
            onLog("❌ ERROR: empty ADB service")
            return false
        }

        val oneWayReboot = AdbServiceCompletionPolicy.expectsOneWayDisconnect(normalizedService)
        val localId = allocateStreamId() ?: return false
        var remoteId = 0
        var opened = false
        var idleTimeouts = 0
        var rebootOpenWritten = false
        var rebootAccepted = false
        val rootReply = if (normalizedService == "root:" || normalizedService == "unroot:") StringBuilder() else null

        onLog("-> adb service: $normalizedService")
        try {
            val payload = "$normalizedService\u0000".toByteArray(Charsets.UTF_8)
            if (oneWayReboot) {
                synchronized(rebootOpenLock) {
                    sendMessageInternal(A_OPEN, localId, 0, payload)
                    rebootOpenWritten = true
                    expectedRebootDisconnectUntilNs = System.nanoTime() + EXPECTED_REBOOT_DISCONNECT_WINDOW_NS
                }
                onLog("ℹ️ ADB reboot service was fully sent; a transport disconnect is expected during the transition.")
            } else {
                sendMessageInternal(A_OPEN, localId, 0, payload)
            }

            while (!cancelled) {
                val header = readHeader(timeoutMs = if (oneWayReboot) 3_000 else 10_000)
                if (header == null) {
                    val signal = currentServiceTerminalSignal()
                    if (AdbServiceCompletionPolicy.isExpectedCompletion(
                            normalizedService,
                            rebootOpenWritten,
                            signal
                        )
                    ) {
                        rebootAccepted = true
                        onLog("✅ ADB reboot command accepted: device started the transition and may temporarily disconnect.")
                        return true
                    }
                    if (signal == AdbServiceCompletionPolicy.TerminalSignal.EXPLICIT_PROTOCOL_FAILURE) {
                        onLog(
                            "❌ ADB protocol failure before service completion: " +
                                "$normalizedService [${currentServiceFailureDetail()}]"
                        )
                        return false
                    }
                    if (!isConnected) {
                        onLog("❌ ADB transport disconnected before service completion: $normalizedService")
                        return false
                    }
                    if (!opened) {
                        onLog("❌ ERROR: ADB service did not respond")
                        return false
                    }
                    idleTimeouts++
                    if (idleTimeouts >= 3) {
                        onLog("❌ ADB service stopped responding before close")
                        return false
                    }
                    continue
                }
                if (!packetTargetsLocalStream(header, localId)) {
                    if (header.dataLength > 0) readData(header.dataLength)
                    acknowledgeRemoteClose(header.arg1, header.arg0)
                    continue
                }
                idleTimeouts = 0

                when (header.command) {
                    A_OKAY -> {
                        remoteId = header.arg0
                        opened = true
                        if (header.dataLength > 0) readData(header.dataLength)
                    }
                    A_WRTE -> {
                        remoteId = header.arg0
                        val data = readData(header.dataLength)
                        sendMessageInternal(A_OKAY, localId, remoteId, EMPTY_PAYLOAD)
                        if (data == null) return false
                        if (rootReply != null && rootReply.length < 4096) rootReply.append(String(data, Charsets.UTF_8).take(4096 - rootReply.length))
                        logServiceOutput(data)
                    }
                    A_CLSE -> {
                        if (header.dataLength > 0) readData(header.dataLength)
                        if (remoteId != 0) sendMessageInternal(A_CLSE, localId, remoteId, EMPTY_PAYLOAD)
                        if (!opened && !oneWayReboot) return false
                        if (rootReply != null && !AdbServiceCompletionPolicy.rootAccepted(normalizedService, rootReply.toString())) {
                            onLog("❌ adbd: " + rootReply.toString().trim().ifEmpty { "No confirmation" })
                            return false
                        }
                        rebootAccepted = oneWayReboot
                        onLog("=== ADB SERVICE CLOSED ===")
                        return true
                    }
                    else -> {
                        if (header.dataLength > 0) readData(header.dataLength)
                        onLog("⚠️ Unexpected ADB packet: cmd=0x${header.command.toString(16)}")
                    }
                }
            }
        } catch (e: Exception) {
            if (!cancelled && AdbServiceCompletionPolicy.isExpectedCompletion(
                    normalizedService,
                    rebootOpenWritten,
                    AdbServiceCompletionPolicy.TerminalSignal.TRANSPORT_FAILURE
                )
            ) {
                rebootAccepted = true
                onLog("✅ ADB reboot command accepted; transport closed during expected reboot hand-off.")
                return true
            }
            onLog("ERROR ADB service: ${e.message ?: e.javaClass.simpleName}")
            return false
        } finally {
            // The peer may close its service stream before the socket or USB transport.
            if (oneWayReboot && !rebootAccepted) clearExpectedRebootDisconnect()
        }

        onLog("⚠️ ADB service cancelled by user")
        return false
    }

    private fun logServiceOutput(data: ByteArray?) {
        if (data == null || data.isEmpty()) return
        val text = String(data, Charsets.UTF_8).replace("\u0000", "")
        if (text.isBlank()) return
        text.split('\n').forEach { rawLine ->
            val line = rawLine.trimEnd('\r')
            if (line.isNotEmpty()) onLog("│ $line")
        }
    }

    fun cancel() = interruptTransfer(byUser = true)

    /** Closing or replacing a transport must not publish incomplete shell redirects
     * as if the user pressed Stop; an ensuing generic service cancel cannot override it. */
    internal fun cancelForTransportShutdown() = interruptTransfer(byUser = false)

    private fun interruptTransfer(byUser: Boolean) {
        synchronized(transferGate) {
            if (!byUser) shuttingDown = true
            if (byUser && !shuttingDown && !transferGate.cancelled && transportFailureCode == null) stoppedByUser = true
            cancelledThroughLocalId = maxOf(cancelledThroughLocalId, nextLocalId - 1)
            cancelled = true
        }
        packetDispatcher?.wakeConsumer()
        synchronized(interactiveShellLock) {
            interactiveShellSession?.stopRequested = true
        }
    }

    // ─── ВНУТРЕННИЕ МЕТОДЫ ───────────────────────────────────────────────────

    private data class AdbHeader(
        val command: Long,
        val arg0: Int,
        val arg1: Int,
        val dataLength: Int,
        val checksum: Int,
        val magic: Int
    )

    private fun sendMessageInternal(command: Long, arg0: Int, arg1: Int, data: ByteArray) = synchronized(adbWriteLock) {
        val checksum = AdbPacketChecksum.compute(data)

        val header = outboundHeaderBuffer
        putIntLe(header, 0, command.toInt())
        putIntLe(header, 4, arg0)
        putIntLe(header, 8, arg1)
        putIntLe(header, 12, data.size)
        putIntLe(header, 16, checksum)
        putIntLe(header, 20, command.inv().toInt())

        wirelessTransport?.let {
            try {
                it.write(header, data)
            } catch (error: IOException) {
                // A failed socket write is wire evidence, even when the reader has
                // not yet delivered its EOF. Keep the original exception as cause.
                throw WireFailure(AdbPacketDispatcher.FailureCode.DEVICE_DISCONNECTED,
                    "ADB wireless write failed: cmd=0x${command.toString(16)}, local=$arg0, remote=$arg1, " +
                        "bytes=${data.size}, generation=${dispatcherGeneration.get()}", error)
            }
            return@synchronized
        }

        if (!bulkWriteFully(header)) throw WireFailure(AdbPacketDispatcher.FailureCode.USB_OUT_FAILED, "ADB header transfer error")
        if (!finishAdbUsbOutTransfer(header.size)) {
            throw WireFailure(AdbPacketDispatcher.FailureCode.USB_OUT_FAILED, "ADB header USB ZLP transfer error (bytes=${header.size})")
        }

        if (data.isNotEmpty()) {
            var offset = 0
            while (offset < data.size) {
                val len = minOf(USB_BULK_CHUNK_BYTES, data.size - offset)
                if (!bulkWriteFully(data, offset, len)) throw WireFailure(AdbPacketDispatcher.FailureCode.USB_OUT_FAILED, "ADB data transfer error")
                offset += len
            }
            if (!finishAdbUsbOutTransfer(data.size)) {
                throw WireFailure(AdbPacketDispatcher.FailureCode.USB_OUT_FAILED, "ADB payload USB ZLP transfer error (bytes=${data.size})")
            }
        }
    }

    private fun putIntLe(target: ByteArray, offset: Int, value: Int) {
        target[offset] = value.toByte()
        target[offset + 1] = (value ushr 8).toByte()
        target[offset + 2] = (value ushr 16).toByte()
        target[offset + 3] = (value ushr 24).toByte()
    }

    private fun readIntLe(source: ByteArray, offset: Int): Int =
        (source[offset].toInt() and 0xFF) or
            ((source[offset + 1].toInt() and 0xFF) shl 8) or
            ((source[offset + 2].toInt() and 0xFF) shl 16) or
            ((source[offset + 3].toInt() and 0xFF) shl 24)

    /**
     * AOSP adb requires a USB zero-length packet at the end of any host OUT
     * header/payload whose byte length is an exact multiple of wMaxPacketSize.
     * Call under adbWriteLock, *after* writing all data bytes and *before*
     * waiting for the stream's A_OKAY. An empty transfer is not an ADB byte.
     * A ZLP failure is a real transport error, never silently retried.
     */
    private fun finishAdbUsbOutTransfer(transferBytes: Int): Boolean {
        val conn = connection ?: return false
        val ep = endpointOut ?: return false
        return AdbUsbBulkOutPolicy.finishTransfer(transferBytes, ep.maxPacketSize) {
            conn.bulkTransfer(ep, EMPTY_PAYLOAD, 0, 0, 5_000)
        }
    }

    private fun bulkWriteFully(data: ByteArray, offset: Int = 0, length: Int = data.size, timeout: Int = 5000): Boolean {
        val conn = connection ?: return false
        val ep = endpointOut ?: return false
        var written = 0
        while (written < length) {
            val sent = conn.bulkTransfer(ep, data, offset + written, length - written, timeout)
            if (sent <= 0) {
                // См. аналогичный комментарий в FastbootProtocol.bulkWrite(): без
                // сброса halted-состояния эндпоинта все последующие передачи на нём
                // (даже маленькие) продолжат проваливаться после одного сбоя.
                clearEndpointHalt(ep)
                return false
            }
            written += sent
        }
        return true
    }

    /**
     * Сброс halted-состояния bulk-эндпоинта через стандартный USB-запрос
     * CLEAR_FEATURE(ENDPOINT_HALT). В Android USB Host API нет метода clearStall,
     * поэтому шлём вручную через controlTransfer на endpoint 0:
     *   bmRequestType=0x02 (standard, host→device, recipient=endpoint),
     *   bRequest=0x01 (CLEAR_FEATURE), wValue=0x00 (ENDPOINT_HALT),
     *   wIndex=адрес эндпоинта.
     */
    private fun clearEndpointHalt(endpoint: UsbEndpoint) {
        val conn = connection ?: return
        runCatching {
            conn.controlTransfer(0x02, 0x01, 0x00, endpoint.address, null, 0, 500)
        }
    }

    private fun startPacketDispatcher() {
        if (packetDispatcher?.snapshot()?.running == true) return
        val generation = dispatcherGeneration.incrementAndGet()
        dispatcherTransportFailed = false
        lastDispatcherSnapshot = null
        lateinit var dispatcher: AdbPacketDispatcher
        dispatcher = AdbPacketDispatcher(
            source = { timeoutMs ->
                try {
                    readCompletePacketDirect(timeoutMs)
                } catch (error: IOException) {
                    AdbPacketDispatcher.ReadResult.Failed(
                        AdbPacketDispatcher.FailureCode.DEVICE_DISCONNECTED,
                        error.message ?: "ADB Wireless debugging connection closed", cause = error
                    )
                }
            },
            onFailure = { code, message ->
                if (dispatcherGeneration.get() == generation) {
                    lastDispatcherSnapshot = dispatcher.snapshot()
                    dispatcherTransportFailed = true
                    // Wake an in-flight socket write before waiting for its reboot OPEN outcome.
                    closeWirelessTransport()
                    runCatching { connection?.close() }
                    connection = null
                    val disconnectLike = code == AdbPacketDispatcher.FailureCode.USB_IN_FAILED ||
                        code == AdbPacketDispatcher.FailureCode.DEVICE_DISCONNECTED
                    val expected = disconnectLike && synchronized(rebootOpenLock) {
                        !cancelled && expectedRebootDisconnectUntilNs?.let { System.nanoTime() - it <= 0L } == true
                    }
                    if (expected) {
                        onLog(
                            "ℹ️ ADB reboot was sent to the device; expected transport disconnect " +
                                "[${code.name}] is not considered an operation error."
                        )
                        onExpectedRebootDisconnect?.invoke()
                    } else {
                        onDiagnostic("❌ ADB reader stopped [${code.name}]: $message")
                        dispatcher.failureCause?.let { onDiagnostic("ADB packet read failed:\n${it.stackTraceToString()}") }
                        cancelled = true
                        onTransportFailure?.invoke(code, message)
                    }
                }
            }
        )
        packetDispatcher = dispatcher
        dispatchedPayloadPacket = null
        if (dispatcher.start()) {
            onLog("✅ ADB single-reader dispatcher started (bounded queue=256)")
        }
    }

    private fun stopPacketDispatcher(reason: String) {
        dispatcherGeneration.incrementAndGet()
        // A socket close wakes the blocking network reader before stop() joins it.
        closeWirelessTransport()
        val dispatcher = packetDispatcher ?: return
        dispatcher.stop()
        lastDispatcherSnapshot = dispatcher.snapshot()
        packetDispatcher = null
        dispatchedPayloadPacket = null
        onLog("ℹ️ ADB dispatcher stopped: $reason")
    }

    private fun readCompletePacketDirect(timeoutMs: Int): AdbPacketDispatcher.ReadResult {
        if (!isConnected) return AdbPacketDispatcher.ReadResult.Closed
        directReadFailureCode = null
        directReadFailureMessage = null
        val header = readHeaderDirect(timeoutMs) ?: return directReadFailureCode?.let { code ->
            AdbPacketDispatcher.ReadResult.Failed(code, directReadFailureMessage ?: "ADB header read failed")
        } ?: if (connection == null) {
            AdbPacketDispatcher.ReadResult.Closed
        } else {
            AdbPacketDispatcher.ReadResult.Timeout
        }
        val probe = activePullProbe?.takeIf { header.command == A_WRTE && header.arg1 == it.localId }
        val started = if (probe != null) System.nanoTime() else 0L
        val payload = if (header.dataLength > 0) {
            readDataDirect(header.dataLength, probe) ?: return AdbPacketDispatcher.ReadResult.Failed(
                directReadFailureCode ?: AdbPacketDispatcher.FailureCode.INVALID_PAYLOAD,
                "ADB payload read/validation failed for cmd=0x${header.command.toString(16)}, bytes=${header.dataLength}" +
                    (directReadFailureMessage?.let { ": $it" } ?: "")
            )
        } else EMPTY_PAYLOAD
        if (probe != null) {
            probe.wireReads.incrementAndGet()
            probe.wireBytes.addAndGet(payload.size.toLong())
            probe.readNs.addAndGet(System.nanoTime() - started)
        }
        return AdbPacketDispatcher.ReadResult.PacketReady(
            AdbPacketDispatcher.Packet(
                command = header.command,
                arg0 = header.arg0,
                arg1 = header.arg1,
                checksum = header.checksum,
                magic = header.magic,
                payload = payload
            )
        )
    }

    private fun readHeader(timeoutMs: Int = 10000): AdbHeader? {
        val readTimeout = captureReadDeadlineNs?.let { deadline ->
            val remainingNs = deadline - System.nanoTime()
            if (remainingNs <= 0L) return null
            minOf(timeoutMs.toLong(), (remainingNs + 999_999L) / 1_000_000L).toInt()
        } ?: timeoutMs
        val dispatcher = packetDispatcher
        if (dispatcher == null) return readHeaderDirect(readTimeout)
        dispatchedPayloadPacket?.let { prior ->
            // A cancelled (or throwing) parser may have retrieved the header but
            // not its payload. The complete bytes are owned by this old local ID;
            // clear them only on the next consumer, never from Ctrl+C's thread.
            if (prior.arg1 in 2..cancelledThroughLocalId) dispatchedPayloadPacket = null
            else {
                onDiagnostic("❌ ADB dispatcher protocol misuse: previous payload was not consumed")
                return null
            }
        }
        val probe = activePullProbe?.takeIf { it.localId >= 0 }
        val started = if (probe != null) System.nanoTime() else 0L
        val packet = try { takeSessionPacket(dispatcher, readTimeout) { cancelled } }
            finally { if (probe != null) probe.consumerWaitNs += System.nanoTime() - started }
        if (packet == null) {
            noteReaderFailure()
            return null
        }
        if (probe != null && packet.arg1 == probe.localId) {
            probe.handedPackets++
            probe.queueAgeNs += System.nanoTime() - packet.receivedAtNs
        }
        if (packet.payload.isNotEmpty()) dispatchedPayloadPacket = packet
        return AdbHeader(packet.command, packet.arg0, packet.arg1, packet.payload.size, packet.checksum, packet.magic)
    }

    /** All ADB consumers, including Recovery sideload, retire stale channel packets
     * here. Timeout slicing never extends the original positive deadline. A zero
     * timeout drains at most one queue capacity without ever blocking. */
    private fun takeSessionPacket(dispatcher: AdbPacketDispatcher, timeoutMs: Int,
                                  allowRetired: (AdbPacketDispatcher.Packet) -> Boolean = { false },
                                  stopWaiting: () -> Boolean): AdbPacketDispatcher.Packet? {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        var immediateBudget = 256
        do {
            val remaining = ((deadline - System.nanoTime() + 999_999L) / 1_000_000L).coerceIn(0L, timeoutMs.toLong())
            val packet = dispatcher.take(remaining.toInt(), stopWaiting) ?: return null
            if (((packet.arg1 in 2..cancelledThroughLocalId && !allowRetired(packet)) || packet.arg1 in openWithoutRemoteId) &&
                (packet.command == A_WRTE || packet.command == A_OKAY || packet.command == A_CLSE)) {
                if (openWithoutRemoteId.remove(packet.arg1) && packet.command != A_CLSE) {
                    acknowledgeRemoteClose(packet.arg1, packet.arg0)
                }
                continue
            }
            return packet
        } while (if (timeoutMs == 0) --immediateBudget > 0 else System.nanoTime() < deadline)
        return null
    }

    private fun readData(length: Int): ByteArray? {
        if (packetDispatcher == null) return readDataDirect(length)
        val packet = dispatchedPayloadPacket ?: return if (length == 0) EMPTY_PAYLOAD else null
        dispatchedPayloadPacket = null
        if (length != packet.payload.size) {
            onDiagnostic("❌ ADB dispatched payload length mismatch: queued=${packet.payload.size}, requested=$length")
            return null
        }
        return packet.payload
    }

    // timeoutMs — параметр для AUTH-ожидания (до 30 сек)
    private fun readHeaderDirect(timeoutMs: Int = 10000): AdbHeader? {
        val buffer = inboundHeaderBuffer
        wirelessTransport?.let {
            it.readFully(buffer)
            return parseInboundHeader(buffer)
        }

        val conn = connection ?: return null
        val ep = endpointIn ?: return null
        var totalRead = 0

        while (totalRead < buffer.size) {
            val read = conn.bulkTransfer(ep, buffer, totalRead, buffer.size - totalRead, timeoutMs)
            if (read <= 0) {
                if (totalRead > 0) {
                    directReadFailureCode = AdbPacketDispatcher.FailureCode.PARTIAL_HEADER_TIMEOUT
                    directReadFailureMessage =
                        "ADB header interrupted after $totalRead/${buffer.size} bytes (result=$read); stream synchronization is no longer trusted"
                    onDiagnostic("❌ $directReadFailureMessage")
                }
                return null
            }
            totalRead += read
        }

        return parseInboundHeader(buffer)
    }

    private fun parseInboundHeader(buffer: ByteArray): AdbHeader? {
        val cmd   = readIntLe(buffer, 0).toLong() and 0xFFFFFFFFL
        val a0    = readIntLe(buffer, 4)
        val a1    = readIntLe(buffer, 8)
        val len   = readIntLe(buffer, 12)
        val chk   = readIntLe(buffer, 16)
        val magic = readIntLe(buffer, 20)

        if (magic != cmd.inv().toInt()) {
            directReadFailureCode = AdbPacketDispatcher.FailureCode.INVALID_HEADER
            directReadFailureMessage = "ADB header magic mismatch: cmd=0x${cmd.toString(16)}, magic=0x${magic.toUInt().toString(16)}"
            onDiagnostic("❌ $directReadFailureMessage")
            return null
        }
        if (len < 0 || len > MAX_PAYLOAD) {
            directReadFailureCode = AdbPacketDispatcher.FailureCode.INVALID_HEADER
            directReadFailureMessage = "ADB header payload length out of range: $len"
            onDiagnostic("❌ $directReadFailureMessage")
            return null
        }

        if (len == 0) {
            if (!AdbPacketChecksum.isValid(
                    chk,
                    EMPTY_PAYLOAD,
                    LOCAL_ADB_VERSION,
                    peerProtocolVersion
                )
            ) {
                directReadFailureCode = AdbPacketDispatcher.FailureCode.CHECKSUM_MISMATCH
                directReadFailureMessage = "ADB empty-payload checksum mismatch for cmd=0x${cmd.toString(16)}: expected=$chk, actual=0"
                onDiagnostic("❌ $directReadFailureMessage")
                return null
            }
            clearPendingInboundPayload()
        } else {
            pendingInboundChecksum = chk
            pendingInboundLength = len
            pendingInboundCommand = cmd
        }
        return AdbHeader(cmd, a0, a1, len, chk, magic)
    }

    private fun readDataDirect(length: Int, probe: AdbPullProbe? = null): ByteArray? {
        if (length < 0 || length > MAX_PAYLOAD) return null

        val wireless = wirelessTransport
        val conn = connection
        val ep = endpointIn
        if (wireless == null && (conn == null || ep == null)) return null

        val expectedChecksum = pendingInboundChecksum
        val expectedLength = pendingInboundLength
        val command = pendingInboundCommand
        clearPendingInboundPayload()

        if (length != expectedLength) {
            directReadFailureCode = AdbPacketDispatcher.FailureCode.INVALID_PAYLOAD
            directReadFailureMessage = "ADB payload length mismatch: header=$expectedLength, requested=$length"
            onDiagnostic("❌ $directReadFailureMessage")
            return null
        }
        if (length == 0) {
            val empty = EMPTY_PAYLOAD
            if (expectedChecksum != null && !AdbPacketChecksum.isValid(
                    expectedChecksum,
                    empty,
                    LOCAL_ADB_VERSION,
                    peerProtocolVersion
                )
            ) {
                directReadFailureCode = AdbPacketDispatcher.FailureCode.CHECKSUM_MISMATCH
                directReadFailureMessage = "ADB payload checksum mismatch for cmd=0x${command.toString(16)}: expected=$expectedChecksum, actual=0"
                onDiagnostic("❌ $directReadFailureMessage")
                return null
            }
            return empty
        }

        val buffer = ByteArray(length)
        if (wireless != null) {
            wireless.readFully(buffer)
        } else {
            val usb = requireNotNull(conn)
            var totalRead = 0
            // Pre-P UsbDeviceConnection truncates requests >16 KiB. Keep legacy size
            // otherwise; successful OUT and unrelated operations are intentionally untouched.
            val limit = if (probe != null) AdbCheckpointedPullPolicy.usbInputLimit(android.os.Build.VERSION.SDK_INT)
                else USB_BULK_CHUNK_BYTES
            while (totalRead < length) {
                // Keep USB transactions bounded and read directly into the final buffer.
                val chunkLength = minOf(limit, length - totalRead)
                probe?.usbInCalls?.incrementAndGet()
                val read = usb.bulkTransfer(ep, buffer, totalRead, chunkLength, 5000)
                if (read <= 0) {
                    directReadFailureCode = if (connection == null) AdbPacketDispatcher.FailureCode.DEVICE_DISCONNECTED else AdbPacketDispatcher.FailureCode.USB_IN_FAILED
                    directReadFailureMessage = "ADB payload USB IN failed after $totalRead/$length bytes (result=$read)"
                    return null
                }
                totalRead += read
            }
        }

        if (expectedChecksum != null && !AdbPacketChecksum.isValid(
                expectedChecksum,
                buffer,
                LOCAL_ADB_VERSION,
                peerProtocolVersion
            )
        ) {
            val actual = AdbPacketChecksum.compute(buffer)
            directReadFailureCode = AdbPacketDispatcher.FailureCode.CHECKSUM_MISMATCH
            directReadFailureMessage = "ADB payload checksum mismatch for cmd=0x${command.toString(16)}: expected=$expectedChecksum, actual=$actual, bytes=$length"
            onDiagnostic("❌ $directReadFailureMessage")
            return null
        }
        return buffer
    }

    private fun closeWirelessTransport() {
        wirelessReady = false
        runCatching { wirelessTransport?.close() }
    }

    fun disconnect() {
        cancelForTransportShutdown()
        stopPacketDispatcher("disconnect")
        adbInterface?.let { iface -> runCatching { connection?.releaseInterface(iface) } }
        runCatching { connection?.close() }
        clearExpectedRebootDisconnect()
        connection   = null
        endpointIn   = null
        endpointOut  = null
        adbInterface = null
        deviceFeatures.clear()
        remoteBanner = ""
        peerProtocolVersion = LOCAL_ADB_VERSION
        clearPendingInboundPayload()
        dispatcherTransportFailed = false
        directReadFailureCode = null
        directReadFailureMessage = null
    }
}
