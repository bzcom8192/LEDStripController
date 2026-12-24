package cc.bzcom.ledstripcontroller

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.ColorLens
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import cc.bzcom.ledstripcontroller.ui.theme.LEDStripControllerTheme
import kotlinx.coroutines.delay
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.time.DurationUnit
import kotlin.time.toDuration
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.material.icons.filled.Build

class MainActivity : ComponentActivity() {
    private lateinit var bleManager: BleManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        bleManager = BleManager(this)

        setContent {
            LEDStripControllerTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    MainScreen(bleManager = bleManager)
                }
            }
        }
    }

    override fun onDestroy() {
        // Otherwise the old GATT stays connected and the strip stops advertising.
        bleManager.close()
        super.onDestroy()
    }
}

@SuppressLint("MissingPermission")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(bleManager: BleManager) {
    val context = LocalContext.current
    var selectedTab by remember { mutableIntStateOf(0) }

    var connectionState by remember { mutableStateOf(ConnectionState.IDLE) }
    val isConnected = connectionState == ConnectionState.READY
    var isScanning by remember { mutableStateOf(false) }
    var deviceName by remember { mutableStateOf("กดสแกนเพื่อค้นหาอุปกรณ์") }
    var foundDevice by remember { mutableStateOf<BluetoothDevice?>(null) }

    // ค่าที่แสดงมาจากอุปกรณ์แล้ว ก่อนหน้านั้นห้ามส่งค่าจากแถบเลื่อน เพราะยังเป็น 0
    var settingsLoaded by remember { mutableStateOf(false) }
    var selectedModeIndex by remember { mutableIntStateOf(0) }
    var brightness by remember { mutableFloatStateOf(0f) }
    var speed by remember { mutableFloatStateOf(0f) }
    var isAudioEnabled by remember { mutableStateOf(false) }
    var audioGain by remember { mutableFloatStateOf(0f) }
    var noiseFloor by remember { mutableFloatStateOf(0f) }

    var editColors by remember { mutableStateOf(EditColors()) }

    var lastResponse by remember { mutableStateOf<ByteArray?>(null) }
    // จำนวนโหมดที่เฟิร์มแวร์มี (null = ยังไม่ทราบ)
    var deviceModeCount by remember { mutableStateOf<Int?>(null) }
    var activeMode by remember { mutableIntStateOf(0) }
    var audioLevel by remember { mutableIntStateOf(0) }
    var uptime by remember { mutableLongStateOf(0) }

    // จำนวน LED ที่อ่านได้จากอุปกรณ์ (null = ยังไม่ทราบ หรือเฟิร์มแวร์ไม่รองรับ)
    var ledCount by remember { mutableStateOf<Int?>(null) }
    var isLedCountBusy by remember { mutableStateOf(false) }

    val pixelColors = remember { mutableStateListOf<Color>().apply { repeat(LedCount.LEGACY) { add(Color.Black) } } }
    var selectedPixelIndex by remember { mutableIntStateOf(-1) }
    var isEraserActive by remember { mutableStateOf(false) }

    // ภาพ Custom Pixel ที่บันทึกในอุปกรณ์ ต้องอ่านให้ครบก่อนส่งกลับ ไม่อย่างนั้นดวงที่ขาดจะถูกทับเป็นสีดำ
    val pictureLoad = remember { PictureLoad() }
    var isPictureLoaded by remember { mutableStateOf(false) }
    var isPictureLoadFailed by remember { mutableStateOf(false) }
    var pictureLoadRequest by remember { mutableIntStateOf(0) }

    var audioBrightMin by remember { mutableFloatStateOf(10f) } // ค่าเริ่มต้น 10%
    var audioBrightMax by remember { mutableFloatStateOf(100f) } // ค่าเริ่มต้น 100%

    // OTA
    var otaUri by remember { mutableStateOf<Uri?>(null) }
    var otaFileName by remember { mutableStateOf("") }
    var otaFileSize by remember { mutableLongStateOf(0L) }
    var otaProgress by remember { mutableFloatStateOf(0f) }
    var otaStatus by remember { mutableStateOf("ยังไม่ได้เลือกไฟล์ firmware") }
    var isOtaRunning by remember { mutableStateOf(false) }
    // ไฟล์ที่ไม่มีชื่อรุ่นของอุปกรณ์นี้ รอให้ผู้ใช้ยืนยัน
    var unconfirmedFirmware by remember { mutableStateOf<ByteArray?>(null) }
    val scope = rememberCoroutineScope()
    var otaEtaText by remember { mutableStateOf("") }
    var otaStartMillis by remember { mutableLongStateOf(0L) }

    // คำสั่งที่แก้ค่าในอุปกรณ์ใช้ได้เมื่อรู้ค่าปัจจุบันแล้ว และไม่ได้กำลังอัปเดตเฟิร์มแวร์
    val isReady = isConnected && settingsLoaded && !isOtaRunning

    // ถ้าจอดับหรือออกจากแอประหว่างอัปเดต การส่งไฟล์จะหยุด
    DisposableEffect(isOtaRunning) {
        val window = (context as android.app.Activity).window
        if (isOtaRunning) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    BackHandler(enabled = isOtaRunning) {
        Toast.makeText(context, "กำลังอัปเดตเฟิร์มแวร์ กรุณารอให้เสร็จก่อน", Toast.LENGTH_SHORT).show()
    }

    fun beginScan() {
        foundDevice = null
        if (startScanning(bleManager, context) { deviceName = it }) isScanning = true
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions: Map<String, Boolean> ->
        if (permissions.all { it.value }) {
            beginScan()
        } else {
            Toast.makeText(context, "จำเป็นต้องได้รับอนุญาต Bluetooth", Toast.LENGTH_SHORT).show()
        }
    }

    val otaFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            otaUri = uri
            otaFileName = ""
            otaFileSize = 0L
            context.contentResolver.query(uri, null, null, null, null)?.use {
                if (it.moveToFirst()) {
                    val nameIdx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = it.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) otaFileName = it.getString(nameIdx) ?: ""
                    if (sizeIdx >= 0 && !it.isNull(sizeIdx)) otaFileSize = it.getLong(sizeIdx)
                }
            }
            otaStatus = "พร้อมอัปเดต: $otaFileName (${otaFileSize} bytes)"
        }
    }

    LaunchedEffect(bleManager) {
        bleManager.onDeviceFound = { device ->
            foundDevice = device
            deviceName = "พบ: ${device.name}\nแตะปุ่มเชื่อมต่อ"
        }
        bleManager.onScanEnded = { result ->
            isScanning = false
            when (result) {
                ScanEnd.FOUND -> Unit
                ScanEnd.STOPPED -> deviceName = "หยุดสแกนแล้ว"
                ScanEnd.TIMEOUT -> deviceName = "ไม่พบ LED-Strip-01 กดสแกนเพื่อลองใหม่"
                ScanEnd.FAILED -> deviceName = "สแกนไม่สำเร็จ กดสแกนเพื่อลองใหม่"
            }
        }
        bleManager.onConnectionStateChange = { state, reason ->
            connectionState = state
            deviceName = when (state) {
                ConnectionState.CONNECTING -> "กำลังเชื่อมต่อ..."
                ConnectionState.SETTING_UP -> "กำลังเตรียมการเชื่อมต่อ..."
                ConnectionState.READY -> "เชื่อมต่อแล้ว: LED-Strip-01"
                ConnectionState.IDLE -> disconnectMessage(reason)
            }
            // 🔥 ถ้าหลุด ให้รีเซ็ตค่าต่างๆ ใน UI เพื่อป้องกันค่าเก่าค้าง
            if (state == ConnectionState.IDLE) {
                activeMode = 0
                audioLevel = 0
                ledCount = null
                deviceModeCount = null
                settingsLoaded = false
                pictureLoad.reset()
                isPictureLoaded = false
                isPictureLoadFailed = false
                // อุปกรณ์อาจถูกเปลี่ยน หรือ Bluetooth ปิดอยู่ ให้เริ่มจากสแกนใหม่
                if (reason == DisconnectReason.CONNECT_FAILED || reason == DisconnectReason.TIMEOUT) foundDevice = null
            }
        }
        bleManager.onWriteFailed = {
            Toast.makeText(context, "ส่งคำสั่งไม่สำเร็จ อุปกรณ์อาจยังใช้ค่าเดิม กรุณาลองใหม่", Toast.LENGTH_SHORT).show()
        }
        bleManager.onCharacteristicReceived = { data ->
            lastResponse = data // แปลงเป็นข้อความเฉพาะตอนที่แท็บสถานะแสดงอยู่
        }
        bleManager.onInputRegisterReceived = { registers ->
            if (registers.size >= 6) {
                audioLevel = registers[4]
                uptime = (registers[2].toLong() shl 16) or registers[1].toLong()
                activeMode = registers[0]
                deviceModeCount = LedMode.countFrom(registers)
            }
        }
        // 🔥 รับค่า Holding Register (Config) ตอนเชื่อมต่อ
        bleManager.onHoldingRegisterReceived = { startAddr, registers ->
            // เฉพาะครั้งแรก คำตอบซ้ำที่มาช้าต้องไม่ทับค่าที่ผู้ใช้กำลังปรับ
            if (startAddr == 0 && registers.size >= 18 && !settingsLoaded) {
                // 1. อัปเดตค่าพื้นฐาน (Register 0-17)
                selectedModeIndex = registers[1].coerceIn(LedMode.NAMES.indices)
                speed = registers[2].toFloat()
                brightness = registers[6].toFloat()
                audioGain = registers[10].toFloat()
                noiseFloor = registers[11].toFloat()
                audioBrightMin = registers[16].toFloat() // 🔥 อ่าน Min Brightness %
                audioBrightMax = registers[17].toFloat() // 🔥 อ่าน Max Brightness %
                isAudioEnabled = (registers[0] and 0x02) != 0

                editColors = editColors.loadedFrom(registers)
                settingsLoaded = true
            } else if (startAddr >= 32) {
                // 2. อัปเดตค่า Custom Pixel (Register 32+)
                val pixelIndex = (startAddr - 32) / 2
                for (i in 0 until registers.size - 1 step 2) {
                    val targetIndex = pixelIndex + (i / 2)
                    // ดวงที่อ่านแล้วอาจถูกผู้ใช้แก้สีไปแล้ว ไม่ต้องทับ
                    if (targetIndex < pixelColors.size && pictureLoad.markReceived(targetIndex)) {
                        pixelColors[targetIndex] = LedColor.fromRegisters(registers[i], registers[i + 1]).toUi()
                    }
                }
                isPictureLoaded = pictureLoad.isComplete(pixelColors.size)
            }
        }
    }

    suspend fun loadLedCount() {
        isLedCountBusy = true
        try {
            // ลองซ้ำหนึ่งครั้ง เผื่อการตอบกลับครั้งแรกหาย
            ledCount = bleManager.readLedCount() ?: bleManager.readLedCount()
        } finally {
            isLedCountBusy = false
        }
    }

    LaunchedEffect(isConnected) {
        if (isConnected) {
            launch {
                while (!settingsLoaded) { // ถามซ้ำจนกว่าจะได้คำตอบ
                    bleManager.queueReadHoldReg(0, 18)
                    delay(1000.toDuration(DurationUnit.MILLISECONDS))
                }
            }
            loadLedCount()
            while (true) {
                bleManager.pollStatus()
                delay(250.toDuration(DurationUnit.MILLISECONDS))
            }
        }
    }

    // ปรับตารางดวงไฟให้ตรงกับจำนวน LED จริง โดยไม่ล้างสีเดิม
    LaunchedEffect(ledCount) {
        val count = ledCount ?: return@LaunchedEffect
        while (pixelColors.size > count) pixelColors.removeAt(pixelColors.lastIndex)
        while (pixelColors.size < count) pixelColors.add(Color.Black)
        if (selectedPixelIndex >= count) selectedPixelIndex = -1
        pictureLoad.shrinkTo(count)
        isPictureLoaded = pictureLoad.isComplete(count)
    }

    // 🔥 อ่านภาพ Custom Pixel จาก ESP32 เมื่อเปิดแท็บสีหรือเลือกโหมด Custom และขอซ้ำเฉพาะส่วนที่หาย
    val needsPicture = isConnected && !isLedCountBusy && !isOtaRunning &&
        (selectedTab == 1 || selectedModeIndex == LedMode.CUSTOM_PIXELS)
    LaunchedEffect(needsPicture, pixelColors.size, pictureLoadRequest) {
        if (!needsPicture) return@LaunchedEffect
        isPictureLoadFailed = false
        repeat(4) {
            val missing = pictureLoad.missingBlocks(pixelColors.size)
            if (missing.isEmpty()) return@LaunchedEffect
            for (leds in missing) {
                bleManager.queueReadHoldReg(LedProtocol.REG_CUSTOM_PIXELS + leds.first * 2, leds.count() * 2)
                delay(150.toDuration(DurationUnit.MILLISECONDS))
            }
            delay(500.toDuration(DurationUnit.MILLISECONDS)) // รอคำตอบสุดท้าย
        }
        isPictureLoadFailed = !isPictureLoaded
    }

    fun applyLedCount(count: Int) {
        if (isLedCountBusy) return
        isLedCountBusy = true
        scope.launch {
            try {
                val reported = bleManager.writeLedCount(count)
                if (reported != null) ledCount = reported
                val message = when (reported) {
                    count -> "ตั้งจำนวน LED เป็น $count ดวงแล้ว"
                    null -> "อุปกรณ์ไม่ยืนยันค่า กรุณาลองใหม่"
                    else -> "ตั้งค่าไม่สำเร็จ อุปกรณ์ยังใช้ $reported ดวง"
                }
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            } finally {
                isLedCountBusy = false
            }
        }
    }

    suspend fun sendFirmware(bytes: ByteArray) {
        otaStatus = "กำลังส่ง firmware (${bytes.size} bytes)..."
        otaStartMillis = System.currentTimeMillis()
        otaEtaText = "กำลังคำนวณเวลา..."
        val result = bleManager.performOtaUpdate(bytes) { current, total ->
            val p = current.toFloat() / total
            otaProgress = p
            val elapsed = System.currentTimeMillis() - otaStartMillis
            otaEtaText = if (p > 0.02f) {
                // เหลือเวลา ≈ elapsed * (1-p) / p
                val secs = ((elapsed * (1f - p) / p) / 1000).toInt()
                if (secs < 60) "เหลือเวลาโดยประมาณ ~$secs วินาที"
                else "เหลือเวลาโดยประมาณ ~${secs / 60} นาที ${secs % 60} วินาที"
            } else "กำลังคำนวณเวลา..."
        }
        otaEtaText = ""
        otaStatus = when (result) {
            OtaResult.SUCCESS ->
                "✅ อัปเดตสำเร็จ อุปกรณ์กำลังรีสตาร์ท กรุณาเชื่อมต่อใหม่ และอย่าปิดไฟอุปกรณ์ภายใน 1 นาที"
            OtaResult.MTU_TOO_SMALL ->
                "❌ ยังไม่ได้เริ่มอัปเดต การเชื่อมต่อนี้ส่งข้อมูลได้ทีละน้อยเกินไป (MTU ${bleManager.mtu} ต้องมีอย่างน้อย ${LedProtocol.OTA_MIN_MTU}) ลองเชื่อมต่อใหม่ หรือใช้โทรศัพท์เครื่องอื่น"
            OtaResult.FAILED -> "❌ อัปเดตไม่สำเร็จ กรุณาลองใหม่"
        }
    }

    fun startOta() {
        val uri = otaUri ?: return
        if (isOtaRunning) return
        isOtaRunning = true
        otaProgress = 0f
        otaStatus = "กำลังอ่านไฟล์..."
        scope.launch {
            try {
                val bytes = try {
                    withContext(Dispatchers.IO) { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { // ไฟล์ถูกลบ หรือไม่มีสิทธิ์อ่านแล้ว
                    null
                }
                if (bytes == null || bytes.isEmpty()) {
                    otaStatus = "❌ ไม่สามารถอ่านไฟล์ได้"
                } else if (withContext(Dispatchers.Default) { FirmwareFile.isForThisStrip(bytes) }) {
                    sendFirmware(bytes)
                } else {
                    otaStatus = "รอการยืนยันไฟล์"
                    unconfirmedFirmware = bytes
                }
            } finally {
                isOtaRunning = false
            }
        }
    }

    unconfirmedFirmware?.let { bytes ->
        fun cancel() {
            unconfirmedFirmware = null
            otaStatus = "ยกเลิกแล้ว ยังไม่ได้ส่งไฟล์ไปยังอุปกรณ์"
        }
        AlertDialog(
            onDismissRequest = { cancel() },
            title = { Text("ไฟล์นี้อาจไม่ใช่ของไฟ LED นี้") },
            text = {
                Text(
                    "ไม่พบชื่อรุ่น ${FirmwareFile.MODEL} ในไฟล์ $otaFileName " +
                        "ถ้าติดตั้งเฟิร์มแวร์ผิดตัว อาจต้องเสียบสาย USB เพื่อแก้ไข ต้องการอัปเดตต่อหรือไม่"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    unconfirmedFirmware = null
                    isOtaRunning = true
                    scope.launch {
                        try {
                            sendFirmware(bytes)
                        } finally {
                            isOtaRunning = false
                        }
                    }
                }) { Text("อัปเดตต่อ") }
            },
            dismissButton = { TextButton(onClick = { cancel() }) { Text("ยกเลิก") } }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("LED Strip Controller") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    icon = { Icon(Icons.Default.Settings, contentDescription = "ควบคุม") },
                    label = { Text("ควบคุม") },
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 }
                )
                NavigationBarItem(
                    icon = { Icon(Icons.Default.ColorLens, contentDescription = "สี") },
                    label = { Text("สี") },
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 }
                )
                NavigationBarItem(
                    icon = { Icon(Icons.Default.Analytics, contentDescription = "สถานะ") },
                    label = { Text("สถานะ") },
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 }
                )
                NavigationBarItem(
                    icon = { Icon(Icons.Default.Build, contentDescription = "OTA") },
                    label = { Text("OTA") },
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 }
                )
            }
        }
    ) { paddingValues ->
        Column(modifier = Modifier
            .fillMaxSize()
            .padding(paddingValues)) {
            when (selectedTab) {
                0 -> ControlTabContent(
                    bleManager, context,
                    connectionState, isReady,
                    isScanning, { beginScan() },
                    foundDevice,
                    deviceName,
                    ledCount, isLedCountBusy, isOtaRunning,
                    { applyLedCount(it) }, { scope.launch { loadLedCount() } },
                    selectedModeIndex, { selectedModeIndex = it }, deviceModeCount,
                    brightness, { brightness = it },
                    speed, { speed = it },
                    isAudioEnabled, { isAudioEnabled = it },
                    audioGain, { audioGain = it },
                    noiseFloor, { noiseFloor = it },
                    audioBrightMin, { audioBrightMin = it },
                    audioBrightMax, { audioBrightMax = it },
                    permissionLauncher
                )
                1 -> ColorTabContent(
                    bleManager, context, isReady, selectedModeIndex, { selectedModeIndex = it },
                    editColors.forMode(selectedModeIndex),
                    { editColors = editColors.withColor(selectedModeIndex, it) },
                    isPictureLoaded, isPictureLoadFailed, { pictureLoadRequest++ },
                    pixelColors, selectedPixelIndex, isEraserActive,
                    { selectedPixelIndex = it }, { isEraserActive = !isEraserActive }
                )
                2 -> StatusTabContent(audioLevel, uptime, activeMode, lastResponse)
                3 -> OtaTabContent(
                    isConnected = isConnected,
                    isOtaRunning = isOtaRunning,
                    otaFileName = otaFileName,
                    otaFileSize = otaFileSize,
                    otaProgress = otaProgress,
                    otaStatus = otaStatus,
                    onPickFile = { otaFileLauncher.launch(arrayOf("*/*")) },
                    onStartOta = { startOta() },
                    otaEtaText = otaEtaText
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ControlTabContent(
    bleManager: BleManager,
    context: android.content.Context,
    connectionState: ConnectionState, isReady: Boolean,
    isScanning: Boolean, onStartScan: () -> Unit,
    foundDevice: BluetoothDevice?,
    deviceName: String,
    ledCount: Int?, isLedCountBusy: Boolean, isOtaRunning: Boolean,
    onApplyLedCount: (Int) -> Unit, onReloadLedCount: () -> Unit,
    selectedModeIndex: Int, onSelectedModeChange: (Int) -> Unit, deviceModeCount: Int?,
    brightness: Float, onBrightnessChange: (Float) -> Unit,
    speed: Float, onSpeedChange: (Float) -> Unit,
    isAudioEnabled: Boolean, onAudioEnabledChange: (Boolean) -> Unit,
    audioGain: Float, onAudioGainChange: (Float) -> Unit,
    noiseFloor: Float, onNoiseFloorChange: (Float) -> Unit,
    audioBrightMin: Float, onAudioBrightMinChange: (Float) -> Unit,
    audioBrightMax: Float, onAudioBrightMaxChange: (Float) -> Unit,
    permissionLauncher: androidx.activity.result.ActivityResultLauncher<Array<String>>
) {
    val isConnected = connectionState == ConnectionState.READY
    val scope = rememberCoroutineScope()
    val isConnecting = connectionState == ConnectionState.CONNECTING || connectionState == ConnectionState.SETTING_UP

    Column(modifier = Modifier
        .fillMaxSize()
        .verticalScroll(rememberScrollState())
        .padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("การเชื่อมต่อ", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))

                Button(
                    onClick = {
                        when {
                            isConnected -> bleManager.disconnect()
                            foundDevice != null -> bleManager.connect(foundDevice)
                            else -> checkPermissionsAndRequest(context, permissionLauncher, onStartScan)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isConnecting && !isScanning && !isOtaRunning, // ระหว่างนี้ใช้ปุ่มยกเลิกด้านล่างแทน
                    colors = ButtonDefaults.buttonColors(
                        containerColor = when {
                            isConnected -> MaterialTheme.colorScheme.error
                            foundDevice != null -> Color(0xFF8aff99)
                            else -> MaterialTheme.colorScheme.primary
                        }
                    )
                ) {
                    Text(
                        when {
                            isConnected -> "ตัดการเชื่อมต่อ"
                            isConnecting -> "กำลังเชื่อมต่อ..."
                            isScanning -> "กำลังสแกน..."
                            foundDevice != null -> "เชื่อมต่อ"
                            else -> "สแกน"
                        }
                    )
                }
                if (isConnecting || isScanning) {
                    OutlinedButton(
                        onClick = { if (isConnecting) bleManager.disconnect() else bleManager.stopScan() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("ยกเลิก")
                    }
                } else if (!isConnected && foundDevice != null) {
                    OutlinedButton(
                        onClick = { checkPermissionsAndRequest(context, permissionLauncher, onStartScan) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("สแกนใหม่")
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(deviceName, style = MaterialTheme.typography.bodySmall)
                if (isConnected && !isReady) {
                    Text(
                        if (isOtaRunning) "กำลังอัปเดตเฟิร์มแวร์ ใช้งานส่วนอื่นได้เมื่อเสร็จ" else "กำลังอ่านค่าจากอุปกรณ์...",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        LedCountCard(
            isConnected = isConnected,
            ledCount = ledCount,
            isBusy = isLedCountBusy,
            isOtaRunning = isOtaRunning,
            onApply = onApplyLedCount,
            onReload = onReloadLedCount
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("โหมดแอนิเมชัน", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                var expanded by remember { mutableStateOf(false) }
                ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = !expanded && isReady }) {
                    OutlinedTextField(
                        value = LedMode.name(selectedModeIndex), onValueChange = {}, readOnly = true, enabled = isReady, label = { Text("เลือกโหมด") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor(
                                type = ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                                enabled = isReady
                            )
                    )
                    ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        LedMode.NAMES.forEachIndexed { index, mode ->
                            DropdownMenuItem(text = { Text(mode) }, onClick = { onSelectedModeChange(index); expanded = false })
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                val isSupported = LedMode.isSupported(selectedModeIndex, deviceModeCount ?: LedMode.LEGACY_COUNT)
                if (isConnected && deviceModeCount != null && !isSupported) {
                    Text(
                        "เฟิร์มแวร์ในอุปกรณ์ยังไม่มีโหมดนี้ กรุณาอัปเดตที่แท็บ OTA ก่อน",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }
                Button(
                    onClick = { bleManager.queueWriteSingleReg(1, selectedModeIndex) },
                    enabled = isReady && isSupported,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("ใช้โหมด")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("ความสว่าง: ${(brightness.toInt() / 255f * 100f).toInt()}%", style = MaterialTheme.typography.titleMedium)
                Slider(value = brightness, onValueChange = onBrightnessChange, valueRange = 0f..255f, steps = 254, enabled = isReady, modifier = Modifier.fillMaxWidth())
                Button(onClick = { bleManager.queueWriteSingleReg(6, brightness.toInt()) }, enabled = isReady, modifier = Modifier.fillMaxWidth()) {
                    Text("ตั้งค่าความสว่าง")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("ความเร็ว (เฟรม): ${speed.toInt()} ms", style = MaterialTheme.typography.titleMedium)
                Slider(value = speed, onValueChange = onSpeedChange, valueRange = 5f..200f, steps = 195, enabled = isReady, modifier = Modifier.fillMaxWidth())
                Button(onClick = { bleManager.queueWriteSingleReg(2, speed.toInt()) }, enabled = isReady, modifier = Modifier.fillMaxWidth()) {
                    Text("ตั้งค่าความเร็ว")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text("ตอบสนองต่อเสียง", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.weight(1f))
                    Switch(checked = isAudioEnabled, enabled = isReady, onCheckedChange = {
                        onAudioEnabledChange(it)
                        bleManager.queueWriteBitMask(0, 1, if (it) 1 else 0)
                        bleManager.queueWriteSingleReg(9, if (it) 0xFFFF else 0x0000)
                    })
                }
                if (isAudioEnabled) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("ความไวเสียง: ${audioGain.toInt()}%", style = MaterialTheme.typography.bodyMedium)
                    Slider(value = audioGain, onValueChange = onAudioGainChange, valueRange = 0f..300f, steps = 300, enabled = isReady, modifier = Modifier.fillMaxWidth())
                    Text("เกณฑ์ตัดเสียงเงียบ: ${noiseFloor.toInt()}", style = MaterialTheme.typography.bodyMedium)
                    Slider(value = noiseFloor, onValueChange = onNoiseFloorChange, valueRange = 0f..500f, steps = 500, enabled = isReady, modifier = Modifier.fillMaxWidth())
                    Button(onClick = {
                        bleManager.queueWriteSingleReg(10, audioGain.toInt())
                        bleManager.queueWriteSingleReg(11, noiseFloor.toInt())
                    }, enabled = isReady, modifier = Modifier.fillMaxWidth()) {
                        Text("ตั้งค่าเสียง")
                    }
                }
            }
        }
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("ช่วงความสว่างเสียง (Brightness Range)", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))

                Text("ขั้นต่ำ: ${audioBrightMin.toInt()}%", style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = audioBrightMin,
                    onValueChange = onAudioBrightMinChange,
                    valueRange = 0f..100f,
                    steps = 100,
                    enabled = isReady,
                    modifier = Modifier.fillMaxWidth()
                )

                Text("สูงสุด: ${audioBrightMax.toInt()}%", style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = audioBrightMax,
                    onValueChange = onAudioBrightMaxChange,
                    valueRange = 0f..100f,
                    steps = 100,
                    enabled = isReady,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(8.dp))
                Button(onClick = {
                    scope.launch {
                        val sent = bleManager.writeRegisters(16 to audioBrightMin.toInt(), 17 to audioBrightMax.toInt())
                        val message = if (sent) "ตั้งค่าช่วงความสว่างแล้ว" else "ตั้งค่าไม่สำเร็จ กรุณาลองใหม่"
                        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                    }
                }, enabled = isReady, modifier = Modifier.fillMaxWidth()) {
                    Text("ตั้งค่าช่วงความสว่าง")
                }
            }
        }
    }
}

@Composable
private fun LedCountCard(
    isConnected: Boolean,
    ledCount: Int?,
    isBusy: Boolean,
    isOtaRunning: Boolean,
    onApply: (Int) -> Unit,
    onReload: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                if (ledCount != null) "จำนวน LED: $ledCount ดวง" else "จำนวน LED",
                style = MaterialTheme.typography.titleMedium
            )
            Spacer(modifier = Modifier.height(8.dp))
            when {
                !isConnected -> Text("เชื่อมต่ออุปกรณ์เพื่อดูและปรับจำนวน", style = MaterialTheme.typography.bodySmall)
                ledCount == null && isBusy -> Text("กำลังอ่านค่าจากอุปกรณ์...", style = MaterialTheme.typography.bodySmall)
                ledCount == null -> {
                    Text(
                        "อ่านค่าไม่ได้ เฟิร์มแวร์ในอุปกรณ์อาจยังไม่รองรับการปรับจำนวน LED",
                        style = MaterialTheme.typography.bodySmall
                    )
                    TextButton(onClick = onReload, enabled = !isOtaRunning) { Text("อ่านค่าอีกครั้ง") }
                }
                else -> LedCountEditor(ledCount, enabled = !isBusy && !isOtaRunning, onApply = onApply)
            }
        }
    }
}

@Composable
private fun LedCountEditor(ledCount: Int, enabled: Boolean, onApply: (Int) -> Unit) {
    var input by remember(ledCount) { mutableStateOf(ledCount.toString()) }
    val newCount = LedCount.parse(input)

    fun step(delta: Int) {
        input = ((input.toIntOrNull() ?: ledCount) + delta).coerceIn(LedCount.MIN, LedCount.MAX).toString()
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        OutlinedButton(onClick = { step(-1) }, enabled = enabled) { Text("−") }
        OutlinedTextField(
            value = input,
            onValueChange = { text -> if (text.length <= 3 && text.all { it in '0'..'9' }) input = text },
            enabled = enabled,
            singleLine = true,
            isError = newCount == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f)
        )
        OutlinedButton(onClick = { step(1) }, enabled = enabled) { Text("+") }
    }
    Text(
        "ใส่ได้ ${LedCount.MIN}–${LedCount.MAX} ดวง และให้พอดีกับกำลังของแหล่งจ่ายไฟ",
        style = MaterialTheme.typography.bodySmall,
        color = if (newCount == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(modifier = Modifier.height(8.dp))
    Button(
        onClick = { newCount?.let(onApply) },
        enabled = enabled && newCount != null && newCount != ledCount,
        modifier = Modifier.fillMaxWidth()
    ) {
        // แสดงค่าเดิมและค่าใหม่บนปุ่ม เพื่อให้เห็นก่อนกดถ้าพิมพ์ผิด
        Text(if (newCount != null && newCount != ledCount) "เปลี่ยนจาก $ledCount เป็น $newCount ดวง" else "ตั้งจำนวน LED")
    }
}

@Composable
fun ColorTabContent(
    bleManager: BleManager, context: android.content.Context, isReady: Boolean,
    selectedModeIndex: Int, onSelectedModeChange: (Int) -> Unit,
    color: LedColor, onColorChange: (LedColor) -> Unit,
    isPictureLoaded: Boolean, isPictureLoadFailed: Boolean, onReloadPicture: () -> Unit,
    pixelColors: MutableList<Color>, selectedPixelIndex: Int, isEraserActive: Boolean,
    onPixelClick: (Int) -> Unit, onEraseToggle: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var isSendingPicture by remember { mutableStateOf(false) }

    Column(modifier = Modifier
        .fillMaxSize()
        .verticalScroll(rememberScrollState())
        .padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("สีคงที่ (Static 1 & 2)", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                Box(modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
                    .padding(4.dp), contentAlignment = Alignment.Center) {
                    Surface(color = color.toUi(), shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxSize()) {}
                    Text("R:${color.r} G:${color.g} B:${color.b}", color = if (color.r + color.g + color.b > 382) Color.Black else Color.White)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("R", color = Color.Red, modifier = Modifier.width(24.dp))
                    Slider(value = color.r.toFloat(), onValueChange = { onColorChange(color.copy(r = it.roundToInt())) }, valueRange = 0f..255f, steps = 254, enabled = isReady, modifier = Modifier.weight(1f))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("G", color = Color.Green, modifier = Modifier.width(24.dp))
                    Slider(value = color.g.toFloat(), onValueChange = { onColorChange(color.copy(g = it.roundToInt())) }, valueRange = 0f..255f, steps = 254, enabled = isReady, modifier = Modifier.weight(1f))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("B", color = Color.Blue, modifier = Modifier.width(24.dp))
                    Slider(value = color.b.toFloat(), onValueChange = { onColorChange(color.copy(b = it.roundToInt())) }, valueRange = 0f..255f, steps = 254, enabled = isReady, modifier = Modifier.weight(1f))
                }
                Button(onClick = {
                    if (selectedModeIndex == LedMode.STATIC1 || selectedModeIndex == LedMode.STATIC2) {
                        scope.launch {
                            val regOffset = if (selectedModeIndex == LedMode.STATIC2) 7 else 4

                            val sent = bleManager.writeRegisters(
                                1 to selectedModeIndex,
                                regOffset to color.highRegister,
                                regOffset + 1 to color.lowRegister
                            )
                            val message = if (sent) "ตั้งค่าสีแล้ว!" else "ตั้งค่าสีไม่สำเร็จ กรุณาลองใหม่"
                            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        Toast.makeText(context, "กรุณาเลือกโหมด Static 1 หรือ 2 ก่อน", Toast.LENGTH_SHORT).show()
                    }
                }, enabled = isReady, modifier = Modifier.fillMaxWidth()) {
                    Text("ใช้สี (Static)")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("กำหนดสีเอง (Custom Pixel)", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = {
                        onSelectedModeChange(LedMode.CUSTOM_PIXELS)
                        bleManager.queueWriteSingleReg(1, LedMode.CUSTOM_PIXELS)
                    },
                    modifier = Modifier.fillMaxWidth(), enabled = isReady
                ) {
                    Text("ใช้งานโหมด Custom Pixel")
                }
                Spacer(modifier = Modifier.height(16.dp))
                Text("เลือกสีแล้วแตะที่ดวงไฟด้านล่าง", style = MaterialTheme.typography.bodyMedium)

                Box(modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
                    .padding(4.dp), contentAlignment = Alignment.Center) {
                    Surface(color = color.toUi(), shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxSize()) {}
                }

                Spacer(modifier = Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text("ตารางดวงไฟ", style = MaterialTheme.typography.bodyMedium)
                    Spacer(modifier = Modifier.weight(1f))
                    Button(
                        onClick = onEraseToggle,
                        colors = ButtonDefaults.buttonColors(containerColor = if (isEraserActive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary)
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = "Eraser", modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (isEraserActive) "ยกเลิกลบ" else "ยางลบ")
                    }
                }

                LazyVerticalGrid(
                    columns = GridCells.Fixed(15),
                    modifier = Modifier
                        .height(200.dp)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(pixelColors.size) { index ->
                        val isSelected = selectedPixelIndex == index
                        Box(
                            modifier = Modifier
                                .aspectRatio(1f)
                                .background(pixelColors[index], shape = CircleShape)
                                .border(
                                    width = if (isSelected) 2.dp else 0.dp,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                                    shape = CircleShape
                                )
                                .clickable(enabled = isReady && isPictureLoaded) {
                                    if (isEraserActive) {
                                        pixelColors[index] = Color.Black
                                    } else {
                                        pixelColors[index] = color.toUi()
                                    }
                                    onPixelClick(index)
                                }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
                if (isReady && !isPictureLoaded) {
                    if (isPictureLoadFailed) {
                        Text(
                            "อ่านภาพเดิมจากอุปกรณ์ไม่ครบ จึงยังแก้สีหรือส่งไม่ได้",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                        TextButton(onClick = onReloadPicture) { Text("อ่านภาพอีกครั้ง") }
                    } else {
                        Text("กำลังอ่านภาพเดิมจากอุปกรณ์...", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Button(
                    onClick = {
                        isSendingPicture = true
                        scope.launch {
                            val sent = bleManager.sendCustomPixels(pixelColors.toList())
                            isSendingPicture = false
                            val message = if (sent) "ส่งค่าสีทั้งหมดแล้ว!" else "ส่งไม่ครบ กรุณาลองใหม่"
                            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(), enabled = isReady && isPictureLoaded && !isSendingPicture
                ) {
                    Text("ส่งค่าสีทั้งหมดไปยัง LED")
                }
            }
        }
    }
}

@Composable
fun StatusTabContent(audioLevel: Int, uptime: Long, activeMode: Int, lastResponse: ByteArray?) {
    Column(modifier = Modifier
        .fillMaxSize()
        .verticalScroll(rememberScrollState())
        .padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("ค่า Realtime", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(12.dp))
                Text("ระดับเสียง (ADC): ${(audioLevel.toFloat() / 4095f * 100f).toUInt()}%", style = MaterialTheme.typography.bodySmall)
                Spacer(modifier = Modifier.height(4.dp))
                VuMeter(level = audioLevel)
                Spacer(modifier = Modifier.height(16.dp))
                Row(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("โหมดปัจจุบัน", style = MaterialTheme.typography.bodySmall)
                        Text(LedMode.name(activeMode), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text("เวลาทำงาน", style = MaterialTheme.typography.bodySmall)
                        Text("${"%02d".format(Locale.US, uptime / 3600)}:${"%02d".format(Locale.US, (uptime % 3600) / 60)}:${"%02d".format(Locale.US, (uptime % 3600) % 60)}", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("บันทึกการตอบสนอง", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                val responseText = lastResponse?.joinToString(" ") { "%02X".format(it) } ?: "-"
                Text("ตอบสนอง: $responseText", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

private fun LedColor.toUi() = Color(r, g, b)

private fun checkPermissionsAndRequest(
    context: android.content.Context,
    permissionLauncher: androidx.activity.result.ActivityResultLauncher<Array<String>>,
    onGranted: () -> Unit
) {
    val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
    val notGranted = permissions.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
    if (notGranted.isEmpty()) onGranted() else permissionLauncher.launch(notGranted.toTypedArray())
}

private fun disconnectMessage(reason: DisconnectReason?) = when (reason) {
    DisconnectReason.LINK_LOST -> "การเชื่อมต่อหลุด กดเชื่อมต่อเพื่อลองใหม่"
    DisconnectReason.CONNECT_FAILED -> "เชื่อมต่อไม่สำเร็จ กดสแกนเพื่อลองใหม่"
    DisconnectReason.TIMEOUT -> "อุปกรณ์ไม่ตอบสนอง กดสแกนเพื่อลองใหม่"
    DisconnectReason.SETUP_FAILED -> "เตรียมการเชื่อมต่อไม่สำเร็จ กดเชื่อมต่อเพื่อลองใหม่"
    DisconnectReason.USER, null -> "ยกเลิกการเชื่อมต่อ"
}

/** Returns true if a scan is now running. Permissions must already be granted. */
@SuppressLint("MissingPermission")
private fun startScanning(bleManager: BleManager, context: android.content.Context, onDeviceNameUpdate: (String) -> Unit): Boolean {
    val bluetoothManager = context.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as BluetoothManager
    if (bluetoothManager.adapter?.isEnabled != true) {
        (context as android.app.Activity).startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 1)
        onDeviceNameUpdate("กรุณาเปิด Bluetooth ก่อน")
        return false
    }
    val started = bleManager.startScan()
    onDeviceNameUpdate(if (started) "กำลังสแกนหา LED-Strip-01..." else "เริ่มสแกนไม่สำเร็จ กรุณาลองใหม่")
    return started
}

@Composable
fun VuMeter(level: Int, maxLevel: Int = 4095) {
    val ratio = (level.toFloat() / maxLevel).coerceIn(0f, 1f)
    Canvas(modifier = Modifier
        .fillMaxWidth()
        .height(40.dp)) {
        val segments = 32
        val barWidth = size.width / segments
        val gap = 2.dp.toPx()
        val actualBarWidth = barWidth - gap
        for (i in 0 until segments) {
            val threshold = (i + 1).toFloat() / segments
            val isActive = ratio >= threshold
            val color = when {
                i < 18 -> Color(0xFF4CAF50)
                i < 26 -> Color(0xFFFFEB3B)
                else -> Color(0xFFF44336)
            }
            drawRect(color = if (isActive) color else Color.Gray.copy(alpha = 0.2f), topLeft = Offset(i * barWidth, 0f), size = Size(actualBarWidth, size.height))
        }
    }
}

@Composable
fun OtaTabContent(
    isConnected: Boolean,
    isOtaRunning: Boolean,
    otaFileName: String,
    otaFileSize: Long,
    otaProgress: Float,
    otaStatus: String,
    onPickFile: () -> Unit,
    onStartOta: () -> Unit,
    otaEtaText: String
) {
    Column(modifier = Modifier
        .fillMaxSize()
        .verticalScroll(rememberScrollState())
        .padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("อัปเดตเฟิร์มแวร์ผ่าน BLE (OTA)", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                Button(onClick = onPickFile, enabled = isConnected && !isOtaRunning,
                    modifier = Modifier.fillMaxWidth()) {
                    Text("เลือกไฟล์ firmware (.bin)")
                }
                Spacer(modifier = Modifier.height(8.dp))
                if (otaFileName.isNotEmpty()) {
                    Text("ไฟล์: $otaFileName", style = MaterialTheme.typography.bodySmall)
                    Text("ขนาด: $otaFileSize bytes", style = MaterialTheme.typography.bodySmall)
                }
                Spacer(modifier = Modifier.height(12.dp))
                Button(onClick = onStartOta,
                    enabled = isConnected && !isOtaRunning && otaFileName.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth()) {
                    Text(if (isOtaRunning) "กำลังอัปเดต..." else "เริ่มอัปเดต OTA")
                }
                Spacer(modifier = Modifier.height(16.dp))
                // Progress bar (ไม่พึ่ง LinearProgressIndicator เพื่อรองรับ material3 ทุกเวอร์ชัน)
                Box(modifier = Modifier.fillMaxWidth().height(8.dp).background(if (isOtaRunning) Color.LightGray else Color.Transparent)) {
                    Box(modifier = Modifier.fillMaxHeight().fillMaxWidth(otaProgress.coerceIn(0f, 1f))
                        .background(Color(0xff32a852)))
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text("ความคืบหน้า: ${(otaProgress * 100).toInt()}%", style = MaterialTheme.typography.bodyMedium)
                if (otaEtaText.isNotEmpty()) {
                    Text(otaEtaText, style = MaterialTheme.typography.bodySmall)
                }
                Text(otaStatus, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}