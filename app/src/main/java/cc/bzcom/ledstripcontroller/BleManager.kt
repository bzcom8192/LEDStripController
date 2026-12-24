package cc.bzcom.ledstripcontroller

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.GeneralSecurityException
import java.util.UUID

/** Why a connection (or connection attempt) ended. */
enum class DisconnectReason { USER, LINK_LOST, CONNECT_FAILED, TIMEOUT, SETUP_FAILED }

enum class ScanEnd { FOUND, STOPPED, TIMEOUT, FAILED }

/**
 * All state in this class is confined to the main thread: GATT and scan callbacks are posted to
 * it, and the command worker runs on it. Call the public API from the main thread.
 */
@SuppressLint("MissingPermission")
class BleManager(private val context: Context) {

    companion object {
        private const val TAG = "BleManager"
        private val SERVICE_UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        private val WRITE_UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        private val NOTIFY_UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val DEVICE_NAME = "LED-Strip-01"

        private const val SCAN_TIMEOUT_MS = 20_000L
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val SETUP_TIMEOUT_MS = 10_000L
        private const val WRITE_TIMEOUT_MS = 5_000L
        private const val LED_COUNT_TIMEOUT_MS = 3_000L
        private const val WRITE_ATTEMPTS = 20
        private const val WRITE_RETRY_MS = 20L
        private const val MAX_REJECTED_WRITES = 5

        private const val OTA_CHALLENGE_TIMEOUT_MS = 2_000L
        private const val OTA_CHALLENGE_ATTEMPTS = 2
        private const val OTA_START_TIMEOUT_MS = 5_000L
        private const val OTA_APPROVAL_TIMEOUT_MS = 65_000L // the device gives up after 60 s
        private const val OTA_END_TIMEOUT_MS = 3_000L
    }

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val tracker = ConnectionTracker()
    private var session: GattSession? = null
    private var timeoutJob: Job? = null

    private var activeScanner: BluetoothLeScanner? = null
    private var scanTimeoutJob: Job? = null

    val connectionState: ConnectionState get() = tracker.state
    val isConnected: Boolean get() = tracker.state == ConnectionState.READY
    val isScanning: Boolean get() = activeScanner != null
    var isOtaRunning = false; private set

    var onDeviceFound: ((BluetoothDevice) -> Unit)? = null
    var onScanEnded: ((ScanEnd) -> Unit)? = null
    /** The reason is only set when the state becomes IDLE. */
    var onConnectionStateChange: ((ConnectionState, DisconnectReason?) -> Unit)? = null
    var onCharacteristicReceived: ((ByteArray) -> Unit)? = null
    var onInputRegisterReceived: ((IntArray) -> Unit)? = null
    var onHoldingRegisterReceived: ((Int, IntArray) -> Unit)? = null

    private val rxFrames = FrameAssembler()
    private var writeDeferred: CompletableDeferred<Boolean>? = null
    private var otaReplies: Channel<ByteArray>? = null // only while an update is running
    private var ledCountDeferred: CompletableDeferred<Int?>? = null
    private var rejectedWrites = 0

    // Queue กลาง: ส่งทีละเฟรม และรอ callback ก่อนส่งเฟรมถัดไป
    private val commandChannel = Channel<ByteArray>(capacity = 64)

    init {
        scope.launch { processCommandQueue() }
    }

    // --- Scan ---
    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            mainHandler.post {
                if (isScanning && result.device.name == DEVICE_NAME) {
                    endScan(ScanEnd.FOUND)
                    onDeviceFound?.invoke(result.device)
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "Scan failed: $errorCode")
            mainHandler.post { endScan(ScanEnd.FAILED) }
        }
    }

    /** False if Bluetooth is off or the scan could not be started. */
    fun startScan(): Boolean {
        if (isScanning) return true
        // Looked up every time: it is null while Bluetooth is off.
        val scanner = bluetoothManager.adapter?.bluetoothLeScanner ?: return false
        try {
            scanner.startScan(scanCallback)
        } catch (e: RuntimeException) { // SecurityException / IllegalStateException (BT turned off)
            Log.e(TAG, "startScan failed", e)
            return false
        }
        activeScanner = scanner
        scanTimeoutJob = scope.launch {
            delay(SCAN_TIMEOUT_MS)
            endScan(ScanEnd.TIMEOUT)
        }
        return true
    }

    fun stopScan() = endScan(ScanEnd.STOPPED)

    private fun endScan(result: ScanEnd) {
        val scanner = activeScanner ?: return
        activeScanner = null
        try {
            scanner.stopScan(scanCallback)
        } catch (e: RuntimeException) {
            Log.w(TAG, "stopScan failed", e)
        }
        onScanEnded?.invoke(result)
        scanTimeoutJob?.cancel()
        scanTimeoutJob = null
    }

    // --- Connection lifecycle ---

    /** Starts a fresh attempt. Ignored while another attempt or connection is active. */
    fun connect(device: BluetoothDevice): Boolean {
        val token = tracker.begin() ?: return false
        stopScan()
        val newSession = GattSession(token)
        session = newSession
        rejectedWrites = 0
        onConnectionStateChange?.invoke(ConnectionState.CONNECTING, null)
        startTimeout(newSession, CONNECT_TIMEOUT_MS)

        val gatt = try {
            device.connectGatt(context, false, newSession, BluetoothDevice.TRANSPORT_LE)
        } catch (e: RuntimeException) {
            Log.e(TAG, "connectGatt failed", e)
            null
        }
        newSession.gatt = gatt
        if (gatt == null) endSession(newSession, DisconnectReason.CONNECT_FAILED)
        return gatt != null
    }

    /** Disconnects, or cancels the attempt in progress. */
    fun disconnect() {
        session?.let { endSession(it, DisconnectReason.USER) }
    }

    /** Releases everything. The instance cannot be used afterwards. */
    fun close() {
        onDeviceFound = null
        onScanEnded = null
        onConnectionStateChange = null
        onCharacteristicReceived = null
        onInputRegisterReceived = null
        onHoldingRegisterReceived = null
        stopScan()
        disconnect()
        scope.cancel()
    }

    private fun startTimeout(target: GattSession, millis: Long) {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(millis)
            Log.w(TAG, "Timed out in state ${tracker.state}")
            endSession(target, DisconnectReason.TIMEOUT)
        }
    }

    /** The only way back to IDLE. Every failure and disconnect path ends here. */
    private fun endSession(ended: GattSession, reason: DisconnectReason) {
        if (!tracker.finish(ended.token)) return
        Log.d(TAG, "Connection ended: $reason")
        session = null

        ended.gatt?.let { gatt ->
            try {
                gatt.disconnect()
                gatt.close()
            } catch (e: RuntimeException) {
                Log.w(TAG, "GATT close failed", e)
            }
        }
        ended.gatt = null
        ended.writeCharacteristic = null

        rxFrames.reset()
        while (commandChannel.tryReceive().isSuccess) { /* drop commands meant for the old link */ }
        writeDeferred?.complete(false)
        otaReplies?.close()
        ledCountDeferred?.complete(null)

        onConnectionStateChange?.invoke(ConnectionState.IDLE, reason)
        // Last, because this may be running inside the timeout job itself.
        timeoutJob?.cancel()
        timeoutJob = null
    }

    /** Callbacks of one connection attempt. Ignored as soon as the attempt is over. */
    private inner class GattSession(val token: Int) : BluetoothGattCallback() {
        var gatt: BluetoothGatt? = null
        var writeCharacteristic: BluetoothGattCharacteristic? = null
        private var mtuRequested = false
        private var notifyRequested = false

        private fun onMain(block: () -> Unit) {
            mainHandler.post { if (tracker.isCurrent(token)) block() }
        }

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) = onMain {
            when {
                newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS -> {
                    Log.w(TAG, "Disconnected, status=$status")
                    val connecting = tracker.state == ConnectionState.CONNECTING
                    endSession(this, if (connecting) DisconnectReason.CONNECT_FAILED else DisconnectReason.LINK_LOST)
                }
                newState == BluetoothProfile.STATE_CONNECTED &&
                    tracker.advance(token, ConnectionState.SETTING_UP) -> {
                    startTimeout(this, SETUP_TIMEOUT_MS)
                    onConnectionStateChange?.invoke(ConnectionState.SETTING_UP, null)
                    if (!gatt.discoverServices()) setupFailed("discoverServices rejected")
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = onMain {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                setupFailed("service discovery status=$status")
            } else if (!mtuRequested) {
                mtuRequested = true
                // A small MTU still works for normal commands, so carry on if this is refused.
                if (!gatt.requestMtu(250)) enableNotifications(gatt)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = onMain {
            Log.d(TAG, "MTU $mtu, status=$status")
            if (mtuRequested) enableNotifications(gatt)
        }

        private fun enableNotifications(gatt: BluetoothGatt) {
            if (notifyRequested) return
            notifyRequested = true
            val service = gatt.getService(SERVICE_UUID)
            val notify = service?.getCharacteristic(NOTIFY_UUID)
            val cccd = notify?.getDescriptor(CCCD_UUID)
            writeCharacteristic = service?.getCharacteristic(WRITE_UUID)
            if (writeCharacteristic == null || notify == null || cccd == null) {
                setupFailed("LED service not found")
            } else if (!gatt.setCharacteristicNotification(notify, true) || !writeCccd(gatt, cccd)) {
                setupFailed("enabling notifications rejected")
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = onMain {
            if (descriptor.uuid != CCCD_UUID) return@onMain
            if (status != BluetoothGatt.GATT_SUCCESS) {
                setupFailed("CCCD write status=$status")
            } else if (tracker.advance(token, ConnectionState.READY)) {
                // Only now is the GATT free to accept commands.
                timeoutJob?.cancel()
                timeoutJob = null
                onConnectionStateChange?.invoke(ConnectionState.READY, null)
            }
        }

        private fun setupFailed(why: String) {
            Log.e(TAG, "Setup failed: $why")
            endSession(this, DisconnectReason.SETUP_FAILED)
        }

        // The pre-API-33 callback; newer Android versions forward to it as well.
        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            // Copy before posting: the stack reuses the characteristic for the next notification.
            val value = characteristic.value?.copyOf() ?: return
            onMain { rxFrames.append(value).forEach(::handleFrame) }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) = onMain {
            if (status != BluetoothGatt.GATT_SUCCESS) Log.e(TAG, "BLE write failed, status=$status")
            writeDeferred?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }
    }

    private fun handleFrame(frame: ByteArray) {
        if (LedProtocol.function(frame) in LedProtocol.FUNC_OTA_START..LedProtocol.FUNC_OTA_ENROLL) {
            otaReplies?.trySend(frame)
        } else {
            LedProtocol.parseRegisters(frame)?.let { block ->
                if (block.func == LedProtocol.FUNC_READ_INPUT) {
                    onInputRegisterReceived?.invoke(block.values)
                } else {
                    if (block.start == LedProtocol.REG_LED_COUNT) ledCountDeferred?.complete(block.values[0])
                    onHoldingRegisterReceived?.invoke(block.start, block.values)
                }
            }
        }
        onCharacteristicReceived?.invoke(frame)
    }

    // --- GATT writes ---
    private fun writeCccd(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor): Boolean {
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        }
        @Suppress("DEPRECATION")
        return descriptor.setValue(value) && gatt.writeDescriptor(descriptor)
    }

    /** Hands a frame to the Bluetooth stack, retrying while it is busy with another operation. */
    private suspend fun writeFrame(frame: ByteArray, writeType: Int): Boolean {
        repeat(WRITE_ATTEMPTS) {
            val gatt = session?.gatt
            val characteristic = session?.writeCharacteristic
            if (!isConnected || gatt == null || characteristic == null) return false
            if (tryWrite(gatt, characteristic, frame, writeType)) return true
            delay(WRITE_RETRY_MS)
        }
        return false
    }

    private fun tryWrite(
        gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, frame: ByteArray, type: Int
    ): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return gatt.writeCharacteristic(characteristic, frame, type) == BluetoothStatusCodes.SUCCESS
        }
        characteristic.writeType = type
        @Suppress("DEPRECATION")
        return characteristic.setValue(frame) && gatt.writeCharacteristic(characteristic)
    }

    // --- Command queue ---
    private suspend fun processCommandQueue() {
        for (frame in commandChannel) {
            val target = session
            if (!isConnected || target == null || isOtaRunning) continue

            val ack = CompletableDeferred<Boolean>()
            writeDeferred = ack
            if (!writeFrame(frame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)) {
                Log.e(TAG, "Write rejected by the Bluetooth stack")
                if (++rejectedWrites >= MAX_REJECTED_WRITES) endSession(target, DisconnectReason.LINK_LOST)
                continue
            }
            rejectedWrites = 0
            if (withTimeoutOrNull(WRITE_TIMEOUT_MS) { ack.await() } == null) {
                // Unacknowledged for this long means the device is gone.
                endSession(target, DisconnectReason.LINK_LOST)
                continue
            }
            // เว้นให้ ESP32 ประกอบ Fragment และตอบกลับก่อนคำสั่งถัดไป
            delay(50)
        }
    }

    private fun enqueue(frame: ByteArray): Boolean =
        isConnected && commandChannel.trySend(frame).isSuccess

    fun queueWriteSingleReg(address: Int, value: Int) = enqueue(LedProtocol.writeSingle(address, value))

    fun queueWriteMultiReg(startAddr: Int, values: IntArray) = enqueue(LedProtocol.writeMulti(startAddr, values))

    fun queueWriteBitMask(address: Int, bitPos: Int, bitVal: Int) = enqueue(LedProtocol.writeBit(address, bitPos, bitVal))

    fun queueReadHoldReg(startAddr: Int, quantity: Int) = enqueue(LedProtocol.readHold(startAddr, quantity))

    fun queueReadInputReg(startAddr: Int, quantity: Int) = enqueue(LedProtocol.readInput(startAddr, quantity))

    fun sendCustomPixels(startLed: Int, colors: List<Color>) {
        val chunkSize = 40 // ส่งทีละ 40 ดวง
        colors.chunked(chunkSize).forEachIndexed { chunkIndex, chunk ->
            // Reg คู่เก็บ R, Reg คี่เก็บ G(บน) B(ล่าง)
            val registers = IntArray(chunk.size * 2)
            chunk.forEachIndexed { j, color ->
                registers[j * 2] = (color.red * 255).toInt() and 0xFF
                registers[j * 2 + 1] =
                    ((color.green * 255).toInt() shl 8) or ((color.blue * 255).toInt() and 0xFF)
            }
            val firstLed = startLed + chunkIndex * chunkSize
            queueWriteMultiReg(LedProtocol.REG_CUSTOM_PIXELS + firstLed * 2, registers)
        }
    }

    // --- LED count ---

    /** The device's LED count, or null if it did not answer or its firmware has no such register. */
    suspend fun readLedCount(): Int? {
        val reply = CompletableDeferred<Int?>()
        ledCountDeferred = reply
        if (!queueReadHoldReg(LedProtocol.REG_LED_COUNT, 1)) return null
        // Old firmware answers 0 here, which is not a valid count.
        return withTimeoutOrNull(LED_COUNT_TIMEOUT_MS) { reply.await() }?.takeIf(LedCount::isValid)
    }

    /** Writes the count and reads it back. Returns what the device now reports, null if unknown. */
    suspend fun writeLedCount(count: Int): Int? {
        if (!LedCount.isValid(count)) return null
        if (!queueWriteSingleReg(LedProtocol.REG_LED_COUNT, count)) return null
        return readLedCount()
    }

    // --- OTA ---

    /**
     * Sends [firmware], signed with this phone's key. If the device does not know the phone yet,
     * someone has to hold its BOOT button first ([OtaStep.WAITING_FOR_BUTTON]).
     */
    suspend fun performOtaUpdate(
        firmware: ByteArray, onStep: (OtaStep) -> Unit, onProgress: (Int, Int) -> Unit
    ): OtaResult = withContext(Dispatchers.Main.immediate) {
        if (!isConnected || isOtaRunning) return@withContext OtaResult.NOT_CONNECTED
        isOtaRunning = true
        val replies = Channel<ByteArray>(Channel.UNLIMITED)
        otaReplies = replies
        try {
            onStep(OtaStep.CHECKING)
            val refusal = startOta(replies, firmware, onStep)
            if (refusal != null) refusal else {
                onStep(OtaStep.SENDING)
                sendFirmware(replies, firmware, onStep, onProgress)
            }
        } finally {
            isOtaRunning = false
            otaReplies = null
        }
    }

    /** Gets the device to accept the update. Returns null once it is ready for data. */
    private suspend fun startOta(
        replies: Channel<ByteArray>, firmware: ByteArray, onStep: (OtaStep) -> Unit
    ): OtaResult? {
        val key = keyOperation { OtaKeyStore.publicKey() } ?: return OtaResult.KEY_ERROR

        var challenge = requestChallenge(replies, key)
        if (challenge == null) {
            if (!isConnected) return OtaResult.NOT_CONNECTED
            // Firmware up to 0.1.1 ignores the question and takes unsigned updates. Newer firmware
            // whose answer got lost refuses this, so nothing is weakened by trying.
            Log.w(TAG, "No OTA challenge, trying the unsigned protocol")
            return startReply(replies, LedProtocol.otaStartLegacy(firmware.size))
        }
        if (challenge.version != OtaAuth.VERSION) return OtaResult.UNSUPPORTED_DEVICE

        if (!challenge.trusted) {
            val refusal = requestApproval(replies, key, onStep)
            if (refusal != null) return refusal
            onStep(OtaStep.CHECKING)
            challenge = requestChallenge(replies, key)
            if (challenge?.trusted != true) return OtaResult.REFUSED
        }

        val nonce = challenge.nonce
        val frame = keyOperation {
            val hash = OtaAuth.sha256(firmware)
            val signature = OtaKeyStore.sign(OtaAuth.message(nonce, firmware.size, hash))
            LedProtocol.otaStart(firmware.size, hash, signature)
        } ?: return OtaResult.KEY_ERROR
        return startReply(replies, frame)
    }

    private suspend fun startReply(replies: Channel<ByteArray>, frame: ByteArray): OtaResult? = when {
        otaRequest(replies, frame, OTA_START_TIMEOUT_MS)?.let(LedProtocol::otaValue) == 1 -> null
        isConnected -> OtaResult.REFUSED
        else -> OtaResult.NOT_CONNECTED
    }

    private suspend fun requestChallenge(replies: Channel<ByteArray>, key: ByteArray): OtaChallenge? {
        val frame = LedProtocol.otaChallenge(OtaAuth.keyId(key))
        // ลองซ้ำ เผื่อการตอบกลับหาย
        repeat(OTA_CHALLENGE_ATTEMPTS) {
            otaRequest(replies, frame, OTA_CHALLENGE_TIMEOUT_MS)?.let(LedProtocol::parseChallenge)?.let { return it }
        }
        return null
    }

    /** Waits until someone holds the BOOT button. Returns null once this phone is approved. */
    private suspend fun requestApproval(
        replies: Channel<ByteArray>, key: ByteArray, onStep: (OtaStep) -> Unit
    ): OtaResult? {
        val first = otaRequest(replies, LedProtocol.otaEnroll(key), OTA_START_TIMEOUT_MS)
        if (first?.let(LedProtocol::otaValue) != OtaAuth.ENROLL_PRESS_BUTTON) {
            return if (isConnected) OtaResult.REFUSED else OtaResult.NOT_CONNECTED
        }
        onStep(OtaStep.WAITING_FOR_BUTTON)
        val decision = awaitReply(replies, LedProtocol.FUNC_OTA_ENROLL, OTA_APPROVAL_TIMEOUT_MS)
        return when {
            decision?.let(LedProtocol::otaValue) == OtaAuth.ENROLL_APPROVED -> null
            !isConnected -> OtaResult.NOT_CONNECTED
            else -> {
                // Withdraw the request, in case only the answer was lost.
                writeFrame(LedProtocol.otaAbort(), BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                OtaResult.NOT_APPROVED
            }
        }
    }

    /** Runs a slow Keystore operation off the main thread. Null if the phone's Keystore fails. */
    private suspend fun <T : Any> keyOperation(block: () -> T): T? = withContext(Dispatchers.Default) {
        try {
            block()
        } catch (e: GeneralSecurityException) {
            Log.e(TAG, "OTA key failed", e)
            null
        } catch (e: RuntimeException) { // ProviderException and friends, depending on the phone
            Log.e(TAG, "OTA key failed", e)
            null
        }
    }

    private suspend fun sendFirmware(
        replies: Channel<ByteArray>, firmware: ByteArray, onStep: (OtaStep) -> Unit, onProgress: (Int, Int) -> Unit
    ): OtaResult {
        val chunkSize = 236

        // OTA_DATA (Fire-and-forget)
        val totalChunks = (firmware.size + chunkSize - 1) / chunkSize
        for (i in 0 until totalChunks) {
            val start = i * chunkSize
            val chunk = firmware.copyOfRange(start, minOf(start + chunkSize, firmware.size))
            if (!writeFrame(LedProtocol.otaData(chunk), BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)) {
                Log.e(TAG, "OTA chunk ${i + 1}/$totalChunks could not be sent")
                return OtaResult.TRANSFER_FAILED
            }
            onProgress(i + 1, totalChunks)
            delay(if ((i + 1) % 400 == 0) 100 else 30)
        }

        onStep(OtaStep.VERIFYING)
        delay(1500)
        val reply = otaRequest(replies, LedProtocol.otaEnd(), OTA_END_TIMEOUT_MS)
        return if (reply?.let(LedProtocol::otaValue) == 1) OtaResult.SUCCESS else OtaResult.NOT_CONFIRMED
    }

    /** Sends [frame] and returns the reply to it, or null if none came. */
    private suspend fun otaRequest(replies: Channel<ByteArray>, frame: ByteArray, timeoutMs: Long): ByteArray? {
        while (replies.tryReceive().isSuccess) { /* drop late replies to earlier requests */ }
        if (!writeFrame(frame, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)) return null
        return awaitReply(replies, LedProtocol.function(frame), timeoutMs)
    }

    private suspend fun awaitReply(replies: Channel<ByteArray>, func: Int, timeoutMs: Long): ByteArray? =
        withTimeoutOrNull(timeoutMs) {
            // endSession() closes the channel, which ends this loop
            for (reply in replies) if (LedProtocol.function(reply) == func) return@withTimeoutOrNull reply
            null
        }
}
