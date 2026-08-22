package cc.bzcom.ledstripcontroller

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.UUID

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

    var isConnected = false
        private set

    var isServicesReady = false
        private set

    var isScanning = false

    var onDeviceFound: ((BluetoothDevice) -> Unit)? = null
    var onConnectionStateChange: ((Boolean) -> Unit)? = null
    var onCharacteristicReceived: ((ByteArray) -> Unit)? = null
    var onInputRegisterReceived: ((IntArray) -> Unit)? = null
    var onHoldingRegisterReceived: ((IntArray) -> Unit)? = null

    private val rxBuffer = ByteArrayOutputStream()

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
    }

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
    }

    fun disconnect() {
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        isConnected = false
        isServicesReady = false  // 🔥 เพิ่มบรรทัดนี้
        rxBuffer.reset()
        isScanning = false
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
    private fun sendBytes(characteristic: BluetoothGattCharacteristic, data: ByteArray) {
        characteristic.value = data
        gatt?.writeCharacteristic(characteristic)
    }

    @Suppress("DEPRECATION")
    private fun writeDescriptor(descriptor: BluetoothGattDescriptor, value: ByteArray) {
        descriptor.value = value
        gatt?.writeDescriptor(descriptor)
    }

    fun sendWriteSingleReg(address: Int, value: Int) {
        val char = writeCharacteristic ?: return
        if (!isConnected) return
        sendBytes(char, buildFrame(0x06, address, value))
    }

    /**
     * ส่งคำสั่ง WRITE_BIT_MASK (Func 0x33) - สำหรับเขียนค่าบิตเฉพาะตำแหน่ง
     * เฟรม: ID(1) + FUNC(1) + ADDR(2) + BIT_POS(1) + BIT_VAL(1) + CRC(2) = 8 ไบต์
     */
    fun sendWriteBitMask(address: Int, bitPos: Int, bitVal: Int) {
        val char = writeCharacteristic ?: return
        if (!isConnected) return

        // สร้างเฟรมแบบ 8-bit สำหรับ bitPos และ bitVal
        val frame = ByteArray(8)
        frame[0] = DEVICE_ID.toByte()
        frame[1] = 0x33.toByte() // WRITE_BIT_MASK
        frame[2] = (address shr 8 and 0xFF).toByte()
        frame[3] = (address and 0xFF).toByte()
        frame[4] = bitPos.toByte() // 8-bit
        frame[5] = bitVal.toByte() // 8-bit

        val crc = calculateCRC16(frame)
        val fullFrame = ByteArray(frame.size + 3)
        fullFrame[0] = (frame.size + 2).toByte()
        System.arraycopy(frame, 0, fullFrame, 1, frame.size)
        fullFrame[frame.size + 1] = (crc shr 8 and 0xFF).toByte()
        fullFrame[frame.size + 2] = (crc and 0xFF).toByte()

//        Log.d(TAG, "Sending WRITE_BIT_MASK: addr=$address, bit=$bitPos, val=$bitVal")
        sendBytes(char, fullFrame)
    }

    fun sendReadInputReg(startAddr: Int, quantity: Int) {
        val char = writeCharacteristic ?: return
        if (!isConnected) return
        sendBytes(char, buildFrame(0x04, startAddr, quantity))
    }

    fun sendReadHoldReg(startAddr: Int, quantity: Int) {
        val char = writeCharacteristic ?: return
        if (!isConnected) return
        sendBytes(char, buildFrame(0x03, startAddr, quantity))
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                isConnected = true
                gatt.discoverServices()
                onConnectionStateChange?.invoke(true)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                isConnected = false
                onConnectionStateChange?.invoke(false)
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
//                Log.d(TAG, "✅ Services discovered")
                val service = gatt.getService(SERVICE_UUID)
                if (service != null) {
                    writeCharacteristic = service.getCharacteristic(WRITE_UUID)
                    notifyCharacteristic = service.getCharacteristic(NOTIFY_UUID)
                    if (notifyCharacteristic != null) {
//                        Log.d(TAG, "🔄 Enabling notifications...")
                        gatt.setCharacteristicNotification(notifyCharacteristic, true)
                        val descriptor = notifyCharacteristic!!.getDescriptor(CCCD_UUID)
                        writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    }
                }
                isServicesReady = true  // 🔥 เพิ่มบรรทัดนี้
            }
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val value = characteristic.value
//            Log.d(TAG, "📥 Raw RX: ${value.size} bytes -> ${value.joinToString(" ") { "%02X".format(it) }}")

            rxBuffer.write(value)
//            Log.d(TAG, "📦 Buffer size now: ${rxBuffer.size()}")

            if (rxBuffer.size() >= 1) {
                val len = rxBuffer.toByteArray()[0].toInt() and 0xFF
                val expectedTotal = len + 1

                if (rxBuffer.size() >= expectedTotal) {
//                    Log.d(TAG, "✅ Frame complete! Expected: $expectedTotal, Got: ${rxBuffer.size()}")

                    val fullFrame = rxBuffer.toByteArray().copyOf(expectedTotal)

                    // 🔥 ลบเฉพาะส่วนที่ประมวลผลแล้วออกจาก Buffer (ป้องกัน Desync)
                    val remaining = rxBuffer.toByteArray().copyOfRange(expectedTotal, rxBuffer.size())
                    rxBuffer.reset()
                    if (remaining.isNotEmpty()) {
                        rxBuffer.write(remaining)
//                        Log.d(TAG, "⚠️ Remaining bytes in buffer: ${remaining.size}")
                    }

                    val funcCode = fullFrame[2].toInt() and 0xFF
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
//                            Log.d(TAG, "📤 Dispatching to onInputRegisterReceived: ${registers.size} regs")
                            onInputRegisterReceived?.invoke(registers)
                        } else if (funcCode == 0x03) {
//                            Log.d(TAG, "📤 Dispatching to onHoldingRegisterReceived: ${registers.size} regs")
                            onHoldingRegisterReceived?.invoke(registers)
                        }
                    } else {
//                        Log.e(TAG, "❌ Invalid frame structure: dataStart=$dataStart, dataEnd=$dataEnd")
                    }
                    onCharacteristicReceived?.invoke(fullFrame)
                } else {
//                    Log.d(TAG, "⏳ Waiting for more data. Expected: $expectedTotal, Got: ${rxBuffer.size()}")
                }
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
//                Log.d(TAG, "✅ Descriptor write successful - Notifications enabled!")
            } else {
//                Log.e(TAG, "❌ Descriptor write failed: $status")
            }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
//                Log.d(TAG, "✅ Characteristic write successful")
            }
        }
    }
}