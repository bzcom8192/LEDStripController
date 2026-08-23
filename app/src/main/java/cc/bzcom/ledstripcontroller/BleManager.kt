package cc.bzcom.ledstripcontroller

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.util.Log
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.time.DurationUnit
import kotlin.time.toDuration

// 🔥 1. กำหนดรูปแบบคำสั่ง BLE ทั้งหมด
sealed class BleCommand {
    data class WriteSingle(val addr: Int, val value: Int) : BleCommand()
    data class WriteMulti(val addr: Int, val values: IntArray) : BleCommand()
    data class WriteBitMask(val addr: Int, val bitPos: Int, val bitVal: Int) : BleCommand()
    data class ReadHold(val addr: Int, val qty: Int) : BleCommand()
    data class ReadInput(val addr: Int, val qty: Int) : BleCommand()
}

@SuppressLint("MissingPermission")
class BleManager(private val context: Context) {

    companion object {
        private const val TAG = "BleManager"
        private val SERVICE_UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        private val WRITE_UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        private val NOTIFY_UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val DEVICE_NAME = "LED-Strip-01"
        private const val DEVICE_ID = 1
    }

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var bluetoothLeScanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var notifyCharacteristic: BluetoothGattCharacteristic? = null

    var isConnected = false; private set
    var isServicesReady = false; private set
    var isScanning = false
    var isConnecting = false

    var onDeviceFound: ((BluetoothDevice) -> Unit)? = null
    var onConnectionStateChange: ((Boolean) -> Unit)? = null
    var onCharacteristicReceived: ((ByteArray) -> Unit)? = null
    var onInputRegisterReceived: ((IntArray) -> Unit)? = null
    var onHoldingRegisterReceived: ((Int, IntArray) -> Unit)? = null

    private val rxBuffer = ByteArrayOutputStream()
    // 🔥 ตัวแปรสำหรับรอ Callback การเขียน
    private var writeDeferred: CompletableDeferred<Boolean>? = null
    private var pendingReadStartAddr: Int = -1

    var isOtaRunning = false; private set
    private var otaAckDeferred: CompletableDeferred<Int>? = null

    // 🔥 2. Centralized Queue (Channel) รองรับคำสั่งค้างได้ 64 คำสั่ง (Backpressure)
    private val commandChannel = Channel<BleCommand>(capacity = 64)

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (result.device.name == DEVICE_NAME) {
                onDeviceFound?.invoke(result.device)
                stopScan()
            }
        }
        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "Scan failed: $errorCode")
        }
    }

    init {
        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bluetoothManager.adapter
        bluetoothLeScanner = bluetoothAdapter?.bluetoothLeScanner

        // 🔥 3. เริ่ม Queue Worker ในพื้นหลัง ทำงานตลอดอายุของ Object
        CoroutineScope(Dispatchers.IO).launch {
            processCommandQueue()
        }
    }

    private suspend fun processCommandQueue() {
        for (command in commandChannel) {
            var success: Boolean = false

            when (command) {
                is BleCommand.WriteSingle -> success = sendWriteSingleRegDirect(command.addr, command.value)
                is BleCommand.WriteMulti -> success = sendWriteMultiRegDirect(command.addr, command.values)
                is BleCommand.WriteBitMask -> success = sendWriteBitMaskDirect(command.addr, command.bitPos, command.bitVal)
                is BleCommand.ReadHold -> {
                    pendingReadStartAddr = command.addr
                    success = sendReadHoldRegDirect(command.addr, command.qty)
                }
                is BleCommand.ReadInput -> success = sendReadInputRegDirect(command.addr, command.qty)
            }

            if (success) {
                // 🔥 รอแค่ 50ms ก็พอ! เพราะเรารอ Callback การส่งเสร็จไปแล้ว
                // 50ms นี้มีไว้เพื่อให้ ESP32 มีเวลาประกอบ Fragment และตอบกลับ (Response) ก่อนที่คำสั่งถัดไปจะมาถึง
                delay(50.toDuration(DurationUnit.MILLISECONDS))
            } else {
                Log.e(TAG, "Command failed, skipping delay to prevent queue stall")
            }
        }
    }

    // --- Public API: โยนคำสั่งเข้า Queue (Non-blocking) ---
    fun queueWriteSingleReg(address: Int, value: Int) {
        commandChannel.trySend(BleCommand.WriteSingle(address, value))
    }

    fun queueWriteMultiReg(startAddr: Int, values: IntArray) {
        commandChannel.trySend(BleCommand.WriteMulti(startAddr, values))
    }

    fun queueWriteBitMask(address: Int, bitPos: Int, bitVal: Int) {
        commandChannel.trySend(BleCommand.WriteBitMask(address, bitPos, bitVal))
    }

    fun queueReadHoldReg(startAddr: Int, quantity: Int) {
        commandChannel.trySend(BleCommand.ReadHold(startAddr, quantity))
    }

    fun queueReadInputReg(startAddr: Int, quantity: Int) {
        commandChannel.trySend(BleCommand.ReadInput(startAddr, quantity))
    }

    private suspend fun sendWriteSingleRegDirect(address: Int, value: Int): Boolean {
        val char = writeCharacteristic ?: return false
        if (!isConnected) return false

        writeDeferred = CompletableDeferred()
        char.value = buildFrame(0x06, address, value)
        gatt?.writeCharacteristic(char)

        return writeDeferred?.await() ?: false // 🔥 รอจนกว่า Callback จะตอบกลับ
    }

    private suspend fun sendWriteBitMaskDirect(address: Int, bitPos: Int, bitVal: Int): Boolean {
        val char = writeCharacteristic ?: return false
        if (!isConnected) return false

        val frame = ByteArray(8)
        frame[0] = DEVICE_ID.toByte()
        frame[1] = 0x33.toByte()
        frame[2] = (address shr 8 and 0xFF).toByte()
        frame[3] = (address and 0xFF).toByte()
        frame[4] = bitPos.toByte()
        frame[5] = bitVal.toByte()
        val crc = calculateCRC16(frame)
        val fullFrame = ByteArray(frame.size + 3)
        fullFrame[0] = (frame.size + 2).toByte()
        System.arraycopy(frame, 0, fullFrame, 1, frame.size)
        fullFrame[frame.size + 1] = (crc shr 8 and 0xFF).toByte()
        fullFrame[frame.size + 2] = (crc and 0xFF).toByte()

        writeDeferred = CompletableDeferred()
        char.value = fullFrame
        gatt?.writeCharacteristic(char)

        return writeDeferred?.await() ?: false
    }

    private suspend fun sendWriteMultiRegDirect(startAddr: Int, values: IntArray): Boolean {
        val char = writeCharacteristic ?: return false
        if (!isConnected) return false

        val qty = values.size
        val byteCount = qty * 2

        // โครงสร้าง Payload สำหรับ Modbus 0x10:
        // ID(1) + Func(1) + StartAddr(2) + Qty(2) + ByteCount(1) + Data(N)
        val payloadSize = 1 + 1 + 2 + 2 + 1 + byteCount
        val payload = ByteArray(payloadSize)

        var idx = 0
        payload[idx++] = DEVICE_ID.toByte()       // 0: ID
        payload[idx++] = 0x10.toByte()            // 1: Function Code (Write Multi Reg)

        payload[idx++] = (startAddr shr 8 and 0xFF).toByte() // 2: Start Addr High
        payload[idx++] = (startAddr and 0xFF).toByte()       // 3: Start Addr Low

        payload[idx++] = (qty shr 8 and 0xFF).toByte()       // 4: Quantity High
        payload[idx++] = (qty and 0xFF).toByte()             // 5: Quantity Low

        payload[idx++] = byteCount.toByte()                  // 6: Byte Count

        // ใส่ข้อมูลสี
        for (i in values.indices) {
            payload[idx++] = (values[i] shr 8 and 0xFF).toByte() // High Byte
            payload[idx++] = (values[i] and 0xFF).toByte()       // Low Byte
        }

        // คำนวณ CRC จาก Payload ทั้งหมด
        val crc = calculateCRC16(payload)

        // สร้างเฟรมสุดท้าย: Length(1) + Payload(N) + CRC(2)
        val fullFrame = ByteArray(payloadSize + 1 + 2)
        fullFrame[0] = (payloadSize + 2).toByte() // Length Byte
        System.arraycopy(payload, 0, fullFrame, 1, payloadSize)
        fullFrame[payloadSize + 1] = (crc shr 8 and 0xFF).toByte()
        fullFrame[payloadSize + 2] = (crc and 0xFF).toByte()

        writeDeferred = CompletableDeferred()
        char.value = fullFrame
        gatt?.writeCharacteristic(char)

        // Debug: พิมพ์เฉพาะ 10 byte แรกเพื่อดูโครงสร้าง
//        val debugBytes = fullFrame.copyOf(minOf(10, fullFrame.size))
//        Log.d(TAG, "Send Multi Frame: ${debugBytes.joinToString(" ") { "%02X".format(it) }}")

        return writeDeferred?.await() ?: false
    }

    private suspend fun sendReadInputRegDirect(startAddr: Int, quantity: Int): Boolean {
        val char = writeCharacteristic ?: return false
        if (!isConnected) return false

        writeDeferred = CompletableDeferred()
        char.value = buildFrame(0x04, startAddr, quantity)
        gatt?.writeCharacteristic(char)

        return writeDeferred?.await() ?: false
    }

    private suspend fun sendReadHoldRegDirect(startAddr: Int, quantity: Int): Boolean {
        val char = writeCharacteristic ?: return false
        if (!isConnected) return false

        writeDeferred = CompletableDeferred()
        char.value = buildFrame(0x03, startAddr, quantity)
        gatt?.writeCharacteristic(char)

        return writeDeferred?.await() ?: false
    }

    // --- Utility & Setup ---
    fun startScan() {
        bluetoothLeScanner?.startScan(scanCallback)
        isScanning = true
    }

    fun stopScan() {
        bluetoothLeScanner?.stopScan(scanCallback)
        isScanning = false
    }

    fun connect(device: BluetoothDevice) {
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        isScanning = false
        isConnecting = true
    }

    private fun cleanup() {
        gatt?.close()
        gatt = null
        isConnected = false
        isServicesReady = false
        isConnecting = false
        isScanning = false
        rxBuffer.reset()
        writeDeferred?.complete(false) // ยกเลิกคำสั่งที่กำลังรออยู่
        writeDeferred = null

        // พยายามหยุด Scan ทุกกรณีเพื่อป้องกัน State ค้าง
        try {
            bluetoothLeScanner?.stopScan(scanCallback)
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping scan during cleanup", e)
        }
    }

    fun disconnect() {
        cleanup()
        onConnectionStateChange?.invoke(false)
    }

    private fun calculateCRC16(data: ByteArray): Int {
        var crc = 0xFFFF
        for (byte in data) {
            crc = crc xor (byte.toInt() and 0xFF)
            for (j in 0 until 8) {
                crc = if (crc and 0x0001 != 0) (crc shr 1) xor 0xA001 else (crc shr 1)
            }
        }
        return ((crc and 0xFF) shl 8) or ((crc shr 8) and 0xFF)
    }

    private fun buildFrame(func: Int, vararg params: Int): ByteArray {
        val frame = ByteArray(2 + params.size * 2)
        frame[0] = DEVICE_ID.toByte()
        frame[1] = func.toByte()
        for (i in params.indices) {
            frame[2 + i * 2] = (params[i] shr 8 and 0xFF).toByte()
            frame[3 + i * 2] = (params[i] and 0xFF).toByte()
        }
        val crc = calculateCRC16(frame)
        val fullFrame = ByteArray(frame.size + 3)
        fullFrame[0] = (frame.size + 2).toByte()
        System.arraycopy(frame, 0, fullFrame, 1, frame.size)
        fullFrame[frame.size + 1] = (crc shr 8 and 0xFF).toByte()
        fullFrame[frame.size + 2] = (crc and 0xFF).toByte()
        return fullFrame
    }

    @Suppress("DEPRECATION")
    private fun writeDescriptor(descriptor: BluetoothGattDescriptor, value: ByteArray) {
        descriptor.value = value
        gatt?.writeDescriptor(descriptor)
    }

    // 🔥 6. ฟังก์ชันส่ง Custom Pixel ที่ใช้ Queue อย่างถูกต้อง
    fun sendCustomPixels(startLed: Int, colors: List<Color>) {
        if (!isConnected || writeCharacteristic == null) return

        CoroutineScope(Dispatchers.IO).launch {
            val chunkSize = 40 // ส่งทีละ 40 ดวง

            // 🔥 สำคัญ: วนลูปตามขนาดของ colors ที่ส่งมาจริงๆ
            for (i in colors.indices step chunkSize) {
                val end = minOf(i + chunkSize, colors.size)
                val chunk = colors.subList(i, end)

                val registers = IntArray(chunk.size * 2)

                // 🔥 ใช้ withIndex เพื่อความชัวร์เรื่องตำแหน่ง j
                for ((j, color) in chunk.withIndex()) {
                    val r = (color.red * 255).toInt()
                    val g = (color.green * 255).toInt()
                    val b = (color.blue * 255).toInt()

                    val regIndex = j * 2

                    // โครงสร้าง: Reg คู่เก็บ R, Reg คี่เก็บ G(บน) B(ล่าง)
                    registers[regIndex] = r and 0xFF
                    registers[regIndex + 1] = (g shl 8) or (b and 0xFF)
                }

                // 🔥 คำนวณ Address เป้าหมายให้ถูกต้อง
                // startLed คือ 0, i คือตำแหน่งเริ่มของก้อนปัจจุบัน
                val targetAddr = 32 + (startLed + i) * 2

//                Log.d(TAG, "targetAddr: $targetAddr, ${registers.contentToString()}")

                queueWriteMultiReg(targetAddr, registers)
            }
//            Log.d(TAG, "✅ Custom Pixels queued successfully")
        }
    }

    private fun buildOtaStartFrame(size: Int): ByteArray {
        val frame = ByteArray(8)
        frame[0] = DEVICE_ID.toByte()
        frame[1] = 0x80.toByte() // OTA_START
        frame[2] = (size shr 24 and 0xFF).toByte()
        frame[3] = (size shr 16 and 0xFF).toByte()
        frame[4] = (size shr 8 and 0xFF).toByte()
        frame[5] = (size and 0xFF).toByte()
        val crc = calculateCRC16(frame)
        val fullFrame = ByteArray(frame.size + 3)
        fullFrame[0] = (frame.size + 2).toByte()
        System.arraycopy(frame, 0, fullFrame, 1, frame.size)
        fullFrame[frame.size + 1] = (crc shr 8 and 0xFF).toByte()
        fullFrame[frame.size + 2] = (crc and 0xFF).toByte()
        return fullFrame
    }

    private fun buildOtaDataFrame(data: ByteArray): ByteArray {
        val frame = ByteArray(2 + data.size)
        frame[0] = DEVICE_ID.toByte()
        frame[1] = 0x81.toByte() // OTA_DATA
        System.arraycopy(data, 0, frame, 2, data.size)
        val crc = calculateCRC16(frame)
        val fullFrame = ByteArray(frame.size + 3)
        fullFrame[0] = (frame.size + 2).toByte()
        System.arraycopy(frame, 0, fullFrame, 1, frame.size)
        fullFrame[frame.size + 1] = (crc shr 8 and 0xFF).toByte()
        fullFrame[frame.size + 2] = (crc and 0xFF).toByte()
        return fullFrame
    }

    private fun buildOtaEndFrame(): ByteArray {
        val frame = ByteArray(2)
        frame[0] = DEVICE_ID.toByte()
        frame[1] = 0x82.toByte() // OTA_END
        val crc = calculateCRC16(frame)
        val fullFrame = ByteArray(frame.size + 3)
        fullFrame[0] = (frame.size + 2).toByte()
        System.arraycopy(frame, 0, fullFrame, 1, frame.size)
        fullFrame[frame.size + 1] = (crc shr 8 and 0xFF).toByte()
        fullFrame[frame.size + 2] = (crc and 0xFF).toByte()
        return fullFrame
    }

    // 🔥 ฟังก์ชันหลักสำหรับส่ง OTA (ใช้ Coroutine)
    suspend fun performOtaUpdate(firmware: ByteArray, onProgress: (Int, Int) -> Unit): Boolean {
        if (!isConnected || writeCharacteristic == null) return false
        isOtaRunning = true

        val char = writeCharacteristic!!
        char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        val chunkSize = 236
        var success = false

        try {
            // 1. OTA_START
            otaAckDeferred = CompletableDeferred()
            char.value = buildOtaStartFrame(firmware.size)
            gatt?.writeCharacteristic(char)

            val startAck = withTimeoutOrNull(5000) { otaAckDeferred?.await() }
            if (startAck != ((0x80 shl 8) or 0x01)) {
                Log.e(TAG, "OTA_START failed or timeout. Ack: $startAck")
                return false
            }

            // 2. OTA_DATA (Fire-and-forget)
            val totalChunks = (firmware.size + chunkSize - 1) / chunkSize
            for (i in 0 until totalChunks) {
                if (!isConnected) break

                val start = i * chunkSize
                val end = minOf(start + chunkSize, firmware.size)
                val chunk = firmware.copyOfRange(start, end)

                char.value = buildOtaDataFrame(chunk)
                gatt?.writeCharacteristic(char)

                onProgress(i + 1, totalChunks)

                if ((i + 1) % 400 == 0) delay(100) else delay(30)
            }

            if (!isConnected) return false

            // 3. OTA_END
            delay(1500.toDuration(DurationUnit.MILLISECONDS))
            otaAckDeferred = CompletableDeferred()
            char.value = buildOtaEndFrame()
            gatt?.writeCharacteristic(char)

            val endAck = withTimeoutOrNull(3000.toDuration(DurationUnit.MILLISECONDS)) { otaAckDeferred?.await() }
            if (endAck == ((0x82 shl 8) or 0x01)) {
                success = true
            } else {
                Log.w(TAG, "OTA_END ack mismatch or timeout. Ack: $endAck")
            }

        } catch (e: Exception) {
            Log.e(TAG, "OTA Exception", e)
        } finally {
            isOtaRunning = false
            otaAckDeferred = null
            writeCharacteristic?.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT // 🔥 คืนค่า
        }
        return success
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                isConnected = true
                isConnecting = false
                gatt.discoverServices()
                onConnectionStateChange?.invoke(true)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                // 🔥 สำคัญ: เรียก cleanup ทันทีเมื่อหลุด
                cleanup()
                onConnectionStateChange?.invoke(false)
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.d(TAG, "Services discovered, requesting MTU...")
                // 🔥 1. ขอเพิ่ม MTU เป็น 250 ไบต์ก่อน (รองรับ Payload ได้ ~247 ไบต์)
                gatt.requestMtu(250)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt?, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.d(TAG, "✅ MTU negotiated to: $mtu bytes")
            } else {
                Log.w(TAG, "⚠️ MTU request failed (status: $status), falling back to default MTU")
            }

            // 🔥 2. ตั้งค่า Characteristic หลังจากเจรจา MTU เสร็จสิ้น (หรือล้มเหลวแต่ยังเชื่อมต่อได้)
            val service = gatt?.getService(SERVICE_UUID)
            if (service != null) {
                writeCharacteristic = service.getCharacteristic(WRITE_UUID)
                notifyCharacteristic = service.getCharacteristic(NOTIFY_UUID)

                if (notifyCharacteristic != null) {
                    gatt?.setCharacteristicNotification(notifyCharacteristic, true)
                    val descriptor = notifyCharacteristic!!.getDescriptor(CCCD_UUID)
                    writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                }
            }

            // 🔥 3. ประกาศว่าพร้อมใช้งานแล้ว
            isServicesReady = true
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val value = characteristic.value ?: return
            rxBuffer.write(value)

            if (rxBuffer.size() >= 1) {
                val len = rxBuffer.toByteArray()[0].toInt() and 0xFF
                val expectedTotal = len + 1

                if (rxBuffer.size() >= expectedTotal) {
                    val fullFrame = rxBuffer.toByteArray().copyOf(expectedTotal)
                    val remaining = rxBuffer.toByteArray().copyOfRange(expectedTotal, rxBuffer.size())
                    rxBuffer.reset()
                    if (remaining.isNotEmpty()) rxBuffer.write(remaining)

                    val funcCode = fullFrame[2].toInt() and 0xFF

                    // 🔥 OTA ACK Interception
                    if (funcCode == 0x80 || funcCode == 0x81 || funcCode == 0x82 || funcCode == 0x83) {
                        if (fullFrame.size >= 7) {
                            val dataVal = ((fullFrame[5].toInt() and 0xFF) shl 8) or (fullFrame[6].toInt() and 0xFF)
                            otaAckDeferred?.complete((funcCode shl 8) or dataVal)
                        }
                        onCharacteristicReceived?.invoke(fullFrame)
                        return
                    }

                    val dataStart = 7
                    val dataEnd = expectedTotal - 2

                    if (dataEnd > dataStart && (dataEnd - dataStart) % 2 == 0) {
                        val numRegs = (dataEnd - dataStart) / 2
                        val registers = IntArray(numRegs)
                        for (i in 0 until numRegs) {
                            registers[i] = ((fullFrame[dataStart + i * 2].toInt() and 0xFF) shl 8) or
                                    (fullFrame[dataStart + i * 2 + 1].toInt() and 0xFF)
                        }

                        if (funcCode == 0x04) {
                            onInputRegisterReceived?.invoke(registers)
                        } else if (funcCode == 0x03) {
                            onHoldingRegisterReceived?.invoke(pendingReadStartAddr, registers)
                            pendingReadStartAddr = -1
                        }
                    }
                    onCharacteristicReceived?.invoke(fullFrame)
                }
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            // No-op
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
//                Log.d(TAG, "BLE Write success")
                writeDeferred?.complete(true)
            } else {
                Log.e(TAG, "BLE Write failed with status: $status")
                writeDeferred?.complete(false)
            }
        }
    }
}