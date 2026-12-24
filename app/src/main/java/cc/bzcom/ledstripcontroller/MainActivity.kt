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
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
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
import kotlin.time.DurationUnit
import kotlin.time.toDuration
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import androidx.compose.material.icons.filled.Build

val MODE_NAMES = listOf(
    "รุ้งวน (Rainbow)",
    "ดาวหาง (Comet)",
    "คลื่น (Waves)",
    "ปัดสี (Color Wipe)",
    "กวาดเร็ว (Fast Sweep)",
    "ดาวหางคู่ (Dual Comet)",
    "ฝนดาวตก (Meteor)",
    "พัลส์ (Pulse)",
    "เรดาร์ (Radar)",
    "สเปกตรัม (Spectrum)",
    "ผสมคลื่น (Mix Waves)",
    "สีคงที่ 1 (Static 1)",
    "สีคงที่ 2 (Static 2)",
    "กำหนดสีเอง (Custom)"
)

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

    var selectedModeIndex by remember { mutableIntStateOf(0) }
    var brightness by remember { mutableFloatStateOf(0f) }
    var speed by remember { mutableFloatStateOf(0f) }
    var isAudioEnabled by remember { mutableStateOf(false) }
    var audioGain by remember { mutableFloatStateOf(0f) }
    var noiseFloor by remember { mutableFloatStateOf(0f) }

    var colorR by remember { mutableFloatStateOf(0f) }
    var colorG by remember { mutableFloatStateOf(0f) }
    var colorB by remember { mutableFloatStateOf(0f) }

    var responseText by remember { mutableStateOf("ตอบสนอง: -") }
    var activeMode by remember { mutableIntStateOf(0) }
    var audioLevel by remember { mutableIntStateOf(0) }
    var uptime by remember { mutableLongStateOf(0) }

    // จำนวน LED ที่อ่านได้จากอุปกรณ์ (null = ยังไม่ทราบ หรือเฟิร์มแวร์ไม่รองรับ)
    var ledCount by remember { mutableStateOf<Int?>(null) }
    var isLedCountBusy by remember { mutableStateOf(false) }

    val pixelColors = remember { mutableStateListOf<Color>().apply { repeat(LedCount.LEGACY) { add(Color.Black) } } }
    var selectedPixelIndex by remember { mutableIntStateOf(-1) }
    var isEraserActive by remember { mutableStateOf(false) }

    var audioBrightMin by remember { mutableFloatStateOf(10f) } // ค่าเริ่มต้น 10%
    var audioBrightMax by remember { mutableFloatStateOf(100f) } // ค่าเริ่มต้น 100%

    // OTA
    var otaUri by remember { mutableStateOf<Uri?>(null) }
    var otaFileName by remember { mutableStateOf("") }
    var otaFileSize by remember { mutableLongStateOf(0L) }
    var otaProgress by remember { mutableFloatStateOf(0f) }
    var otaStatus by remember { mutableStateOf("ยังไม่ได้เลือกไฟล์ firmware") }
    var isOtaRunning by remember { mutableStateOf(false) }
    var otaStep by remember { mutableStateOf<OtaStep?>(null) }
    val scope = rememberCoroutineScope()
    var otaEtaText by remember { mutableStateOf("") }
    var otaStartMillis by remember { mutableLongStateOf(0L) }

    fun beginScan() {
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
            }
        }
        bleManager.onCharacteristicReceived = { data ->
            responseText = "ตอบสนอง: ${data.joinToString(" ") { "%02X".format(it) }}"
        }
        bleManager.onInputRegisterReceived = { registers ->
            if (registers.size >= 6) {
                audioLevel = registers[4]
                uptime = (registers[2].toLong() shl 16) or registers[1].toLong()
                activeMode = registers[0]
            }
        }
        // 🔥 รับค่า Holding Register (Config) ตอนเชื่อมต่อ
        bleManager.onHoldingRegisterReceived = { startAddr, registers ->
            if (startAddr == 0 && registers.size >= 18) {
                // 1. อัปเดตค่าพื้นฐาน (Register 0-17)
                selectedModeIndex = registers[1].coerceIn(0, MODE_NAMES.size - 1)
                speed = registers[2].toFloat()
                brightness = registers[6].toFloat()
                audioGain = registers[10].toFloat()
                noiseFloor = registers[11].toFloat()
                audioBrightMin = registers[16].toFloat() // 🔥 อ่าน Min Brightness %
                audioBrightMax = registers[17].toFloat() // 🔥 อ่าน Max Brightness %
                isAudioEnabled = (registers[0] and 0x02) != 0

                if (selectedModeIndex == 12) {
                    colorR = (registers[7] and 0xFF).toFloat()
                    colorG = ((registers[8] shr 8) and 0xFF).toFloat()
                    colorB = (registers[8] and 0xFF).toFloat()
                } else if (selectedModeIndex != 13) { // ไม่ทับสีถ้าเป็นโหมด Custom
                    colorR = (registers[4] and 0xFF).toFloat()
                    colorG = ((registers[5] shr 8) and 0xFF).toFloat()
                    colorB = (registers[5] and 0xFF).toFloat()
                }
            } else if (startAddr >= 32) {
                // 2. อัปเดตค่า Custom Pixel (Register 32+)
                val pixelIndex = (startAddr - 32) / 2
                for (i in 0 until registers.size - 1 step 2) {
                    val targetIndex = pixelIndex + (i / 2)
                    if (targetIndex < pixelColors.size) {
                        val r = (registers[i] and 0xFF).toFloat()
                        val g = ((registers[i + 1] shr 8) and 0xFF).toFloat()
                        val b = (registers[i + 1] and 0xFF).toFloat()
                        pixelColors[targetIndex] = Color(r / 255f, g / 255f, b / 255f)
                    }
                }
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
            bleManager.queueReadHoldReg(0, 18)
            loadLedCount()
            while (true) {
                if (!bleManager.isOtaRunning) bleManager.queueReadInputReg(0, 6)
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
    }

    // 🔥 อ่านค่า Custom Pixel จาก ESP32 เมื่อโหมดเป็น Custom (13) และเชื่อมต่ออยู่
    LaunchedEffect(selectedModeIndex, isConnected, ledCount) {
        if (isConnected && selectedModeIndex == 13) {
            val totalPixels = ledCount ?: LedCount.LEGACY
            val chunkPixels = 20

            for (i in 0 until totalPixels step chunkPixels) {
                val qty = minOf(chunkPixels, totalPixels - i)
                val startAddr = LedProtocol.REG_CUSTOM_PIXELS + i * 2
                bleManager.queueReadHoldReg(startAddr, qty * 2) // ใช้ queue
                delay(150.toDuration(DurationUnit.MILLISECONDS))
            }
        }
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

    fun startOta() {
        val uri = otaUri ?: return
        scope.launch(Dispatchers.IO) {
            isOtaRunning = true
            otaProgress = 0f
            otaStatus = "กำลังอ่านไฟล์..."
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            if (bytes == null) {
                otaStatus = "❌ ไม่สามารถอ่านไฟล์ได้"
                isOtaRunning = false
                return@launch
            }
            val result = bleManager.performOtaUpdate(bytes, onStep = { step ->
                otaStep = step
                otaStatus = when (step) {
                    OtaStep.CHECKING -> "กำลังตรวจสอบสิทธิ์กับอุปกรณ์..."
                    OtaStep.WAITING_FOR_BUTTON -> "รอการกดปุ่ม BOOT บนบอร์ด..."
                    OtaStep.SENDING -> "กำลังส่ง firmware (${bytes.size} bytes)..."
                    OtaStep.VERIFYING -> "ส่งครบแล้ว กำลังรออุปกรณ์ตรวจสอบ..."
                }
                if (step == OtaStep.SENDING) {
                    otaStartMillis = System.currentTimeMillis()
                    otaEtaText = "กำลังคำนวณเวลา..."
                }
            }) { current, total ->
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
            isOtaRunning = false
            otaStep = null
            otaEtaText = ""
            otaStatus = otaResultMessage(result)
        }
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
                    connectionState,
                    isScanning, { beginScan() },
                    foundDevice,
                    deviceName,
                    ledCount, isLedCountBusy, isOtaRunning,
                    { applyLedCount(it) }, { scope.launch { loadLedCount() } },
                    selectedModeIndex, { selectedModeIndex = it },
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
                    bleManager, context, isConnected, selectedModeIndex,
                    colorR, colorG, colorB,
                    { colorR = it }, { colorG = it }, { colorB = it },
                    pixelColors, selectedPixelIndex, isEraserActive,
                    { selectedPixelIndex = it }, { isEraserActive = !isEraserActive }
                )
                2 -> StatusTabContent(audioLevel, uptime, activeMode, responseText)
                3 -> OtaTabContent(
                    isConnected = isConnected,
                    isOtaRunning = isOtaRunning,
                    isWaitingForButton = otaStep == OtaStep.WAITING_FOR_BUTTON,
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
    connectionState: ConnectionState,
    isScanning: Boolean, onStartScan: () -> Unit,
    foundDevice: BluetoothDevice?,
    deviceName: String,
    ledCount: Int?, isLedCountBusy: Boolean, isOtaRunning: Boolean,
    onApplyLedCount: (Int) -> Unit, onReloadLedCount: () -> Unit,
    selectedModeIndex: Int, onSelectedModeChange: (Int) -> Unit,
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
                    enabled = !isConnecting && !isScanning, // ระหว่างนี้ใช้ปุ่มยกเลิกด้านล่างแทน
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
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(deviceName, style = MaterialTheme.typography.bodySmall)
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
                ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = !expanded }) {
                    OutlinedTextField(
                        value = MODE_NAMES[selectedModeIndex], onValueChange = {}, readOnly = true, label = { Text("เลือกโหมด") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor(
                                type = ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                                enabled = true
                            )
                    )
                    ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        MODE_NAMES.forEachIndexed { index, mode ->
                            DropdownMenuItem(text = { Text(mode) }, onClick = { onSelectedModeChange(index); expanded = false })
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Button(onClick = { if (isConnected) bleManager.queueWriteSingleReg(1, selectedModeIndex) }, modifier = Modifier.fillMaxWidth()) {
                    Text("ใช้โหมด")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("ความสว่าง: ${(brightness.toInt() / 255f * 100f).toInt()}%", style = MaterialTheme.typography.titleMedium)
                Slider(value = brightness, onValueChange = onBrightnessChange, valueRange = 0f..255f, steps = 254, modifier = Modifier.fillMaxWidth())
                Button(onClick = { if (isConnected) bleManager.queueWriteSingleReg(6, brightness.toInt()) }, modifier = Modifier.fillMaxWidth()) {
                    Text("ตั้งค่าความสว่าง")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("ความเร็ว (เฟรม): ${speed.toInt()} ms", style = MaterialTheme.typography.titleMedium)
                Slider(value = speed, onValueChange = onSpeedChange , valueRange = 5f..200f, steps = 195, modifier = Modifier.fillMaxWidth())
                Button(onClick = { if (isConnected) bleManager.queueWriteSingleReg(2, speed.toInt()) }, modifier = Modifier.fillMaxWidth()) {
                    Text("ตั้งค่าความเร็ว")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text("ตอบสนองต่อเสียง", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.weight(1f))
                    Switch(checked = isAudioEnabled, onCheckedChange = {
                        onAudioEnabledChange(it)
                        if (isConnected) {
                            bleManager.queueWriteBitMask(0, 1, if (it) 1 else 0)
                            if (it) bleManager.queueWriteSingleReg(9, 0xFFFF) else bleManager.queueWriteSingleReg(9, 0x0000)
                        }
                    })
                }
                if (isAudioEnabled) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("ความไวเสียง: ${audioGain.toInt()}%", style = MaterialTheme.typography.bodyMedium)
                    Slider(value = audioGain, onValueChange = onAudioGainChange, valueRange = 0f..300f, steps = 300, modifier = Modifier.fillMaxWidth())
                    Text("เกณฑ์ตัดเสียงเงียบ: ${noiseFloor.toInt()}", style = MaterialTheme.typography.bodyMedium)
                    Slider(value = noiseFloor, onValueChange = onNoiseFloorChange, valueRange = 0f..500f, steps = 500, modifier = Modifier.fillMaxWidth())
                    Button(onClick = {
                        if (isConnected) {
                            bleManager.queueWriteSingleReg(10, audioGain.toInt())
                            bleManager.queueWriteSingleReg(11, noiseFloor.toInt())
                        }
                    }, modifier = Modifier.fillMaxWidth()) {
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
                    modifier = Modifier.fillMaxWidth()
                )

                Text("สูงสุด: ${audioBrightMax.toInt()}%", style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = audioBrightMax,
                    onValueChange = onAudioBrightMaxChange,
                    valueRange = 0f..100f,
                    steps = 100,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(8.dp))
                Button(onClick = {
                    if (isConnected) {
                        bleManager.queueWriteSingleReg(16, audioBrightMin.toInt())
                        bleManager.queueWriteSingleReg(17, audioBrightMax.toInt())
                        Toast.makeText(context, "ตั้งค่าช่วงความสว่างแล้ว", Toast.LENGTH_SHORT).show()
                    }
                }, modifier = Modifier.fillMaxWidth()) {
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
    bleManager: BleManager, context: android.content.Context, isConnected: Boolean, selectedModeIndex: Int,
    colorR: Float, colorG: Float, colorB: Float,
    onColorRChange: (Float) -> Unit, onColorGChange: (Float) -> Unit, onColorBChange: (Float) -> Unit,
    pixelColors: MutableList<Color>, selectedPixelIndex: Int, isEraserActive: Boolean,
    onPixelClick: (Int) -> Unit, onEraseToggle: () -> Unit
) {
    val scope = rememberCoroutineScope()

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
                    Surface(color = Color(colorR / 255f, colorG / 255f, colorB / 255f), shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxSize()) {}
                    Text("R:${colorR.toInt()} G:${colorG.toInt()} B:${colorB.toInt()}", color = if ((colorR + colorG + colorB) > 382) Color.Black else Color.White)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("R", color = Color.Red, modifier = Modifier.width(24.dp))
                    Slider(value = colorR, onValueChange = onColorRChange, valueRange = 0f..255f, steps = 254, modifier = Modifier.weight(1f))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("G", color = Color.Green, modifier = Modifier.width(24.dp))
                    Slider(value = colorG, onValueChange = onColorGChange, valueRange = 0f..255f, steps = 254, modifier = Modifier.weight(1f))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("B", color = Color.Blue, modifier = Modifier.width(24.dp))
                    Slider(value = colorB, onValueChange = onColorBChange, valueRange = 0f..255f, steps = 254, modifier = Modifier.weight(1f))
                }
                Button(onClick = {
                    if (isConnected && (selectedModeIndex == 11 || selectedModeIndex == 12)) {
                        scope.launch {
                            val colorHigh = colorR.toInt()
                            val colorLow = (colorG.toInt() shl 8) or colorB.toInt()
                            val regOffset = if (selectedModeIndex == 12) 7 else 4

                            // ใช้ queue และลบ delay ทิ้งได้เลย เพราะ Queue Worker จะเว้นระยะ 100ms ให้เอง!
                            bleManager.queueWriteSingleReg(1, selectedModeIndex)
                            bleManager.queueWriteSingleReg(regOffset, colorHigh)
                            bleManager.queueWriteSingleReg(regOffset + 1, colorLow)

                            Toast.makeText(context, "ตั้งค่าสีแล้ว!", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        Toast.makeText(context, "กรุณาเลือกโหมด Static 1 หรือ 2 ก่อน", Toast.LENGTH_SHORT).show()
                    }
                }, modifier = Modifier.fillMaxWidth()) {
                    Text("ใช้สี (Static)")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("กำหนดสีเอง (Custom Pixel)", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = { if (isConnected) bleManager.queueWriteSingleReg(1, 13) },
                    modifier = Modifier.fillMaxWidth(), enabled = isConnected
                ) {
                    Text("ใช้งานโหมด Custom Pixel")
                }
                Spacer(modifier = Modifier.height(16.dp))
                Text("เลือกสีแล้วแตะที่ดวงไฟด้านล่าง", style = MaterialTheme.typography.bodyMedium)

                Box(modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
                    .padding(4.dp), contentAlignment = Alignment.Center) {
                    Surface(color = Color(colorR / 255f, colorG / 255f, colorB / 255f), shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxSize()) {}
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
                                .clickable {
                                    if (isEraserActive) {
                                        pixelColors[index] = Color.Black
                                    } else {
                                        pixelColors[index] =
                                            Color(colorR / 255f, colorG / 255f, colorB / 255f)
                                    }
                                    onPixelClick(index)
                                }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
                Button(
                    onClick = {
                        if (isConnected) {
                            bleManager.sendCustomPixels(0, pixelColors)
                            Toast.makeText(context, "ส่งค่าสีทั้งหมดแล้ว!", Toast.LENGTH_SHORT).show()
                            Log.d("BleManager", "pixelColors $pixelColors")
                        }
                    },
                    modifier = Modifier.fillMaxWidth(), enabled = isConnected
                ) {
                    Text("ส่งค่าสีทั้งหมดไปยัง LED")
                }
            }
        }
    }
}

@Composable
fun StatusTabContent(audioLevel: Int, uptime: Long, activeMode: Int, responseText: String) {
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
                        val modeName = if (activeMode < MODE_NAMES.size) MODE_NAMES[activeMode] else "Unknown ($activeMode)"
                        Text(modeName, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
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
                Text(responseText, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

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
    DisconnectReason.CONNECT_FAILED -> "เชื่อมต่อไม่สำเร็จ กดเชื่อมต่อเพื่อลองใหม่"
    DisconnectReason.TIMEOUT -> "อุปกรณ์ไม่ตอบสนอง กดเชื่อมต่อเพื่อลองใหม่"
    DisconnectReason.SETUP_FAILED -> "เตรียมการเชื่อมต่อไม่สำเร็จ กดเชื่อมต่อเพื่อลองใหม่"
    DisconnectReason.USER, null -> "ยกเลิกการเชื่อมต่อ"
}

private fun otaResultMessage(result: OtaResult) = when (result) {
    OtaResult.SUCCESS -> "✅ อัปเดตสำเร็จ อุปกรณ์กำลังรีสตาร์ท กรุณาเชื่อมต่อใหม่"
    OtaResult.NOT_CONNECTED -> "❌ การเชื่อมต่อหลุด กรุณาเชื่อมต่อแล้วลองใหม่"
    OtaResult.KEY_ERROR -> "❌ มือถือสร้างหรือใช้กุญแจยืนยันตัวตนไม่ได้ ลองรีสตาร์ทมือถือ " +
        "ถ้ายังไม่ได้ให้ติดตั้งแอปใหม่ แล้วกดปุ่ม BOOT บนบอร์ดยืนยันอีกครั้ง"
    OtaResult.UNSUPPORTED_DEVICE -> "❌ เฟิร์มแวร์ในอุปกรณ์ใหม่กว่าที่แอปนี้รองรับ กรุณาอัปเดตแอป"
    OtaResult.NOT_APPROVED -> "❌ ไม่ได้รับการยืนยันจากปุ่ม BOOT ภายในเวลา กดเริ่มอัปเดตเพื่อลองใหม่"
    OtaResult.REFUSED -> "❌ อุปกรณ์ปฏิเสธการอัปเดต ตรวจสอบว่าไฟล์ถูกต้องและไม่ใหญ่เกินไป แล้วลองใหม่"
    OtaResult.TRANSFER_FAILED -> "❌ ส่งข้อมูลไม่ครบ เฟิร์มแวร์เดิมยังอยู่ กรุณาลองใหม่"
    OtaResult.NOT_CONFIRMED -> "❌ อุปกรณ์ไม่ยืนยันว่าอัปเดตสำเร็จ กรุณาเชื่อมต่อใหม่แล้วลองอีกครั้ง"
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
    isWaitingForButton: Boolean,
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
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = if (isWaitingForButton) {
                CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
            } else CardDefaults.cardColors()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    if (isWaitingForButton) "กดปุ่ม BOOT บนบอร์ดค้างไว้ 1 วินาที" else "การอนุญาตให้มือถือเครื่องนี้อัปเดต",
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    if (isWaitingForButton) {
                        "ไฟสถานะบนบอร์ดจะกะพริบถี่ระหว่างรอ กดภายใน 60 วินาที แล้วการอัปเดตจะเริ่มเอง " +
                            "กดเฉพาะเมื่อหน้าจอนี้แสดงอยู่"
                    } else {
                        "ครั้งแรก หรือหลังเปลี่ยนมือถือ/ติดตั้งแอปใหม่ แอปจะให้กดปุ่ม BOOT บนบอร์ดเพื่อยืนยัน " +
                            "ครั้งต่อไปไม่ต้องกด อุปกรณ์จำมือถือได้ทีละ 1 เครื่อง เครื่องที่ยืนยันล่าสุดจะแทนเครื่องเดิม"
                    },
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}