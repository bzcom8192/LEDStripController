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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** Why a connection (or connection attempt) ended. */
enum class DisconnectReason { USER, LINK_LOST, CONNECT_FAILED, TIMEOUT, SETUP_FAILED }

enum class ScanEnd { FOUND, STOPPED, TIMEOUT, FAILED }

enum class OtaResult { SUCCESS, MTU_TOO_SMALL, FAILED }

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
        private const val DEFAULT_MTU = 23
        private const val WRITE_BUSY_MS = 400L
        // The device can be busy erasing flash, and radio fades last longer than for a single command.
        private const val OTA_WRITE_BUSY_MS = 5_000L
        private const val WRITE_RETRY_MS = 20L
        private const val MAX_REJECTED_WRITES = 5
        private const val COMMAND_GAP_MS = 10L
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
    /** A write that nobody waits for could not be delivered although the connection is still up. */
    var onWriteFailed: (() -> Unit)? = null

    private val rxFrames = FrameAssembler()
    private var writeDeferred: CompletableDeferred<Boolean>? = null
    private var otaAckDeferred: CompletableDeferred<Int>? = null
    private var ledCountDeferred: CompletableDeferred<Int?>? = null
    private var rejectedWrites = 0
    private var otaRejected = false

    // Queue กลาง: ส่งทีละเฟรม และรอ callback ก่อนส่งเฟรมถัดไป
    private val commands =
        CommandQueue(poll = Command(LedProtocol.readInput(0, LedProtocol.INPUT_POLL_COUNT), isWrite = false))

    init {
        scope.launch { commands.run(::process) }
    }

    /** Packet size agreed with the device. */
    val mtu: Int get() = session?.mtu ?: DEFAULT_MTU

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
        onWriteFailed = null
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
        commands.clear() // they were meant for the old link
        writeDeferred?.complete(false)
        otaAckDeferred?.complete(-1)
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
        var mtu = DEFAULT_MTU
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
            if (status == BluetoothGatt.GATT_SUCCESS) this.mtu = mtu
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
        val func = frame[2].toInt() and 0xFF
        if (func in LedProtocol.FUNC_OTA_START..LedProtocol.FUNC_OTA_ABORT) {
            if (frame.size >= 7) {
                val result = LedProtocol.word(frame, 5)
                // The device only answers a data chunk when writing it to flash failed.
                if (func == LedProtocol.FUNC_OTA_DATA && result == 0) otaRejected = true
                otaAckDeferred?.complete((func shl 8) or result)
            }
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
    private suspend fun writeFrame(frame: ByteArray, writeType: Int, busyMs: Long = WRITE_BUSY_MS): Boolean {
        val target = session ?: return false
        return retryWhileBusy(busyMs, WRITE_RETRY_MS, canContinue = { isConnected && session === target }) {
            val gatt = target.gatt
            val characteristic = target.writeCharacteristic
            gatt != null && characteristic != null && tryWrite(gatt, characteristic, frame, writeType)
        }
    }

    private suspend fun writeOtaFrame(frame: ByteArray) =
        writeFrame(frame, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE, OTA_WRITE_BUSY_MS)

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
    private suspend fun process(command: Command) {
        val delivered = deliver(command.frame)
        if (command.result != null) command.result.complete(delivered)
        else if (!delivered && command.isWrite && isConnected) onWriteFailed?.invoke()
    }

    /** Sends one frame. True if the device has acknowledged it. */
    private suspend fun deliver(frame: ByteArray): Boolean {
        val target = session
        if (!isConnected || target == null || isOtaRunning) return false

        val ack = CompletableDeferred<Boolean>()
        writeDeferred = ack
        if (!writeFrame(frame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)) {
            Log.e(TAG, "Write rejected by the Bluetooth stack")
            if (++rejectedWrites >= MAX_REJECTED_WRITES) endSession(target, DisconnectReason.LINK_LOST)
            return false
        }
        rejectedWrites = 0
        val acknowledged = withTimeoutOrNull(WRITE_TIMEOUT_MS) { ack.await() }
        if (acknowledged == null) {
            // Unacknowledged for this long means the device is gone.
            endSession(target, DisconnectReason.LINK_LOST)
            return false
        }
        // The device handles a frame before it acknowledges the write, so its reply is already
        // on the way. The gap only leaves room for a reply that needs several notifications.
        delay(COMMAND_GAP_MS)
        return acknowledged
    }

    private fun enqueue(command: Command): Boolean = isConnected && !isOtaRunning && commands.offer(command)

    private fun enqueueWrite(frame: ByteArray): Boolean {
        val queued = enqueue(Command(frame, isWrite = true))
        if (!queued) onWriteFailed?.invoke()
        return queued
    }

    /** Sends all frames and waits. True only if the device has acknowledged every one of them. */
    private suspend fun writeAndWait(frames: List<ByteArray>): Boolean {
        val results = frames.map { frame ->
            val result = CompletableDeferred<Boolean>()
            if (!enqueue(Command(frame, isWrite = true, result))) result.complete(false)
            result
        }
        return results.awaitAll().all { it }
    }

    fun queueWriteSingleReg(address: Int, value: Int) = enqueueWrite(LedProtocol.writeSingle(address, value))

    fun queueWriteBitMask(address: Int, bitPos: Int, bitVal: Int) = enqueueWrite(LedProtocol.writeBit(address, bitPos, bitVal))

    fun queueReadHoldReg(startAddr: Int, quantity: Int) =
        enqueue(Command(LedProtocol.readHold(startAddr, quantity), isWrite = false))

    /** Asks for the status registers. */
    fun pollStatus() {
        if (isConnected && !isOtaRunning) commands.offerPoll()
    }

    /** Writes (address, value) pairs in order. True if the device has received all of them. */
    suspend fun writeRegisters(vararg registers: Pair<Int, Int>): Boolean =
        writeAndWait(registers.map { (address, value) -> LedProtocol.writeSingle(address, value) })

    /** True if the device has received the whole picture. */
    suspend fun sendCustomPixels(colors: List<Color>): Boolean {
        val chunkSize = 40 // ส่งทีละ 40 ดวง
        val frames = colors.chunked(chunkSize).mapIndexed { chunkIndex, chunk ->
            // Reg คู่เก็บ R, Reg คี่เก็บ G(บน) B(ล่าง)
            val registers = IntArray(chunk.size * 2)
            chunk.forEachIndexed { j, color ->
                val (high, low) = LedProtocol.pixelRegisters(color.red, color.green, color.blue)
                registers[j * 2] = high
                registers[j * 2 + 1] = low
            }
            LedProtocol.writeMulti(LedProtocol.REG_CUSTOM_PIXELS + chunkIndex * chunkSize * 2, registers)
        }
        return writeAndWait(frames)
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
    suspend fun performOtaUpdate(firmware: ByteArray, onProgress: (Int, Int) -> Unit): OtaResult =
        withContext(Dispatchers.Main.immediate) {
            if (!isConnected || isOtaRunning) return@withContext OtaResult.FAILED
            if (mtu < LedProtocol.OTA_MIN_MTU) return@withContext OtaResult.MTU_TOO_SMALL
            isOtaRunning = true
            otaRejected = false
            var success = false
            try {
                success = sendFirmware(firmware, onProgress)
                if (success) OtaResult.SUCCESS else OtaResult.FAILED
            } finally {
                // Otherwise the strip stays dark, waiting for the rest. Gives up at once if the link is gone.
                if (!success) withContext(NonCancellable) { writeOtaFrame(LedProtocol.otaAbort()) }
                isOtaRunning = false
                otaAckDeferred = null
            }
        }

    private suspend fun sendFirmware(firmware: ByteArray, onProgress: (Int, Int) -> Unit): Boolean {
        val chunkSize = LedProtocol.OTA_CHUNK_BYTES
        if (!otaRequest(LedProtocol.otaStart(firmware.size), LedProtocol.FUNC_OTA_START, 5000)) return false

        // OTA_DATA (Fire-and-forget)
        val totalChunks = (firmware.size + chunkSize - 1) / chunkSize
        for (i in 0 until totalChunks) {
            val start = i * chunkSize
            val chunk = firmware.copyOfRange(start, minOf(start + chunkSize, firmware.size))
            if (!writeOtaFrame(LedProtocol.otaData(chunk))) {
                Log.e(TAG, "OTA chunk ${i + 1}/$totalChunks could not be sent")
                return false
            }
            if (otaRejected) {
                Log.e(TAG, "Device rejected the firmware at chunk ${i + 1}/$totalChunks")
                return false
            }
            onProgress(i + 1, totalChunks)
            delay(if ((i + 1) % 400 == 0) 100 else 30)
        }

        delay(1500)
        return otaRequest(LedProtocol.otaEnd(), LedProtocol.FUNC_OTA_END, 3000)
    }

    private suspend fun otaRequest(frame: ByteArray, func: Int, timeoutMs: Long): Boolean {
        val reply = CompletableDeferred<Int>()
        otaAckDeferred = reply
        if (!writeOtaFrame(frame)) return false
        val ack = withTimeoutOrNull(timeoutMs) { reply.await() }
        if (ack != ((func shl 8) or 1)) Log.e(TAG, "OTA command 0x%02X failed, ack=$ack".format(func))
        return ack == ((func shl 8) or 1)
    }
}
