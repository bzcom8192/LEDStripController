package cc.bzcom.ledstripcontroller

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.icu.util.TimeUnit
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.ColorLong
import androidx.compose.animation.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import cc.bzcom.ledstripcontroller.ui.theme.LEDStripControllerTheme
import kotlinx.coroutines.delay
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.fromColorLong
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.time.DurationUnit
import kotlin.time.toDuration

// รายชื่อโหมด (แปลเป็นภาษาไทย)
val MODE_NAMES = listOf(
    "รุ้งวน (Rainbow)", "ดาวหาง (Comet)", "คลื่น (Waves)", "ปัดสี (Color Wipe)",
    "กวาดเร็ว (Fast Sweep)", "ดาวหางคู่ (Dual Comet)", "ฝนดาวตก (Meteor)",
    "พัลส์ (Pulse)", "เรดาร์ (Radar)", "สเปกตรัม (Spectrum)",
    "ผสมคลื่น (Mix Waves)", "สีคงที่ 1 (Static 1)", "สีคงที่ 2 (Static 2)"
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
}

@SuppressLint("MissingPermission")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(bleManager: BleManager) {
    val context = LocalContext.current

    // --- UI State ---
    var isConnected by remember { mutableStateOf(false) }
    var isConnecting by remember { mutableStateOf(false) }
    var deviceName by remember { mutableStateOf("กดสแกนเพื่อค้นหาอุปกรณ์") }
    var foundDevice by remember { mutableStateOf<BluetoothDevice?>(null) }

    var selectedModeIndex by remember { mutableIntStateOf(0) }
    var brightness by remember { mutableFloatStateOf(0f) }
    var speed by remember { mutableFloatStateOf(0f) }
    var isAudioEnabled by remember { mutableStateOf(false) }
    var audioGain by remember { mutableFloatStateOf(100f) }
    var noiseFloor by remember { mutableFloatStateOf(50f) }

    var colorR by remember { mutableFloatStateOf(255f) }
    var colorG by remember { mutableFloatStateOf(255f) }
    var colorB by remember { mutableFloatStateOf(255f) }

    var responseText by remember { mutableStateOf("ตอบสนอง: -") }
    var activeMode by remember { mutableIntStateOf(0) }
    var audioLevel by remember { mutableIntStateOf(0) }
    var uptime by remember { mutableLongStateOf(0)}

    // --- Permission Launcher ---
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions: Map<String, Boolean> ->
        val allGranted = permissions.all { (_, value) -> value }
        if (allGranted) {
            startScanning(bleManager, context) { name -> deviceName = name }
        } else {
            Toast.makeText(context, "จำเป็นต้องได้รับอนุญาต Bluetooth", Toast.LENGTH_SHORT).show()
        }
    }

    // --- BLE Callbacks ---
    LaunchedEffect(bleManager) {
        bleManager.onDeviceFound = { device: BluetoothDevice ->
            foundDevice = device
            deviceName = "พบ: ${device.name}\nแตะปุ่มเชื่อมต่อ"
        }
        bleManager.onConnectionStateChange = { connected ->
            isConnected = connected
            isConnecting = false
            deviceName = if (connected) "เชื่อมต่อแล้ว: LED-Strip-01" else "ยกเลิกการเชื่อมต่อ"
        }
        bleManager.onCharacteristicReceived = { data ->
            responseText = "ตอบสนอง: ${data.joinToString(" ") { "%02X".format(it) }}"
        }

        // 🔥 รับค่า Input Register (Realtime)
        bleManager.onInputRegisterReceived = { registers ->
            if (registers.size >= 6) {
                audioLevel = registers[4] // u16_audioLevelRaw
                // 🔥 แก้ไขตรงนี้: Low อยู่ index 1, High อยู่ index 2 (ต้องใช้ toLong() เพื่อป้องกัน Overflow)
                uptime = (registers[2].toLong() shl 16) or registers[1].toLong()
                activeMode = registers[0] // u16_activeMode
            }
        }

        // 🔥 รับค่า Holding Register (Config) ตอนเชื่อมต่อ
        bleManager.onHoldingRegisterReceived = { registers ->
            if (registers.size >= 16) {
                // อัปเดต UI ให้ตรงกับค่าใน ESP32
                selectedModeIndex = registers[1].coerceIn(0, MODE_NAMES.size - 1)
                speed = registers[2].toFloat()
                brightness = registers[6].toFloat()
                audioGain = registers[10].toFloat()
                noiseFloor = registers[11].toFloat()
                isAudioEnabled = (registers[0] and 0x02) != 0

                if (selectedModeIndex == 12) { // Static 2
                    colorR = (registers[7] and 0xFF).toFloat()
                    colorG = ((registers[8] shr 8) and 0xFF).toFloat()
                    colorB = (registers[8] and 0xFF).toFloat()
                } else { // Static 1 หรือโหมดอื่น
                    colorR = (registers[4] and 0xFF).toFloat()
                    colorG = ((registers[5] shr 8) and 0xFF).toFloat()
                    colorB = (registers[5] and 0xFF).toFloat()
                }

//                android.util.Log.d("MainActivity", "✅ Holding Regs Updated successfully!")
            }
        }
    }
    // Timer สำหรับอ่านค่า Input Register ทุก 1 วินาที
    LaunchedEffect(isConnected) {
        if (isConnected) {
            // 🔥 รอให้ Services พร้อมก่อน (สูงสุด 3 วินาที)
            var waitCount = 0
            while (!bleManager.isServicesReady && waitCount < 30) {
                delay(100.toDuration(DurationUnit.MILLISECONDS))
                waitCount++
            }

            if (bleManager.isServicesReady) {
                // 1. ดึง Config ทั้งหมด (Holding Reg 0-15)
                bleManager.sendReadHoldReg(0, 16)

                // 2. รอ 150ms ให้ Android BLE stack ส่งข้อมูลเสร็จ
                delay(150.toDuration(DurationUnit.MILLISECONDS))

                // 3. ดึงค่า Realtime ครั้งแรก
                bleManager.sendReadInputReg(0, 6)

                // 4. วนลูปอ่านค่า Realtime ทุก 1 วินาที
                while (isConnected) {
                    delay(250.toDuration(DurationUnit.MILLISECONDS))
                    bleManager.sendReadInputReg(0, 6)
                }
            } else {
                Log.e("MainActivity", " Services not ready after 3 seconds!")
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("ตัวควบคุมไฟ LED") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {

            // ===== ส่วนที่ 1: การเชื่อมต่อ + Animation =====
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("การเชื่อมต่อ", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.height(8.dp))

                    // Animation ตอนเชื่อมต่อ (แก้ไขแล้ว: ลบตัวแปร rotation ที่ไม่ได้ใช้)
                    AnimatedVisibility(
                        visible = isConnecting,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically()
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(32.dp),
                                strokeWidth = 3.dp
                            )
                            Spacer(modifier = Modifier.width(16.dp))
                            Text(
                                "กำลังเชื่อมต่อ...",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Button(
                        onClick = {
                            if (isConnected) {
                                // 🔥 รีเซ็ต isConnecting ทันทีเพื่อให้ปุ่มกลับมาใช้งานได้ในกรณี disconnect ล่าช้า
                                isConnecting = false
                                bleManager.disconnect()
                                isConnected = false
                            } else if (foundDevice != null) {
                                isConnecting = true
                                deviceName = "กำลังเชื่อมต่อ..."
                                bleManager.connect(foundDevice!!)
                            } else {
                                checkPermissionsAndRequest(
                                    context = context,
                                    permissionLauncher = permissionLauncher,
                                    onGranted = {
                                        startScanning(bleManager, context) { name ->
                                            deviceName = name
                                        }
                                    }
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isConnecting,
                        colors = ButtonColors(
                            when {
                                isConnected -> MaterialTheme.colorScheme.error
                                foundDevice != null -> Color(0xFF8aff99)
                                else -> MaterialTheme.colorScheme.primary
                            },
                            Color.Unspecified,
                            Color.Unspecified,
                            Color.Unspecified
                        )
                    ) {
                        Text(
                            when {
                                isConnected -> "ตัดการเชื่อมต่อ"
                                isConnecting -> "กำลังเชื่อมต่อ..."
                                foundDevice != null -> "เชื่อมต่อ"
                                bleManager.isScanning -> "กำลังสแกน..."
                                else -> "สแกน"
                            }
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Text(deviceName, style = MaterialTheme.typography.bodySmall)
                    Text(
                        if (isConnected) "สถานะ: เชื่อมต่อแล้ว" else "สถานะ: ยังไม่เชื่อมต่อ",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            // ===== ส่วนที่ 2: โหมดแอนิเมชัน =====
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("โหมดแอนิเมชัน", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.height(8.dp))

                    var expanded by remember { mutableStateOf(false) }

                    ExposedDropdownMenuBox(
                        expanded = expanded,
                        onExpandedChange = { expanded = !expanded }
                    ) {
                        OutlinedTextField(
                            value = MODE_NAMES[selectedModeIndex],
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("เลือกโหมด") },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .menuAnchor(
                                    type = ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                                    enabled = true
                                )
                        )
                        ExposedDropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false }
                        ) {
                            MODE_NAMES.forEachIndexed { index, mode ->
                                DropdownMenuItem(
                                    text = { Text(mode) },
                                    onClick = {
                                        selectedModeIndex = index
                                        expanded = false
                                    }
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = {
                            if (isConnected) {
                                bleManager.sendWriteSingleReg(1, selectedModeIndex)
                                Toast.makeText(context, "เปลี่ยนโหมด: ${MODE_NAMES[selectedModeIndex]}", Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("ใช้โหมด")
                    }
                }
            }

            // ===== ส่วนที่ 3: ความสว่าง =====
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("ความสว่าง: ${(brightness.toInt() / 255f * 100f).toInt()}%", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.height(8.dp))

                    Slider(
                        value = brightness,
                        onValueChange = { brightness = it },
                        valueRange = 0f..255f,
                        steps = 254,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = {
                            if (isConnected) {
                                bleManager.sendWriteSingleReg(6, brightness.toInt())
                                Toast.makeText(context, "ตั้งค่าความสว่าง: ${brightness.toInt()}", Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("ตั้งค่าความสว่าง")
                    }
                }
            }

            // ===== ส่วนที่ 4: ความเร็ว =====
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("ความเร็ว (เฟรม): ${speed.toInt()} ms", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("ค่าน้อย = เร็วขึ้น", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(modifier = Modifier.height(8.dp))

                    Slider(
                        value = speed,
                        onValueChange = { speed = it },
                        valueRange = 5f..200f,
                        steps = 195,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = {
                            if (isConnected) {
                                bleManager.sendWriteSingleReg(2, speed.toInt())
                                Toast.makeText(context, "ตั้งค่าความเร็ว: ${speed.toInt()}ms", Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("ตั้งค่าความเร็ว")
                    }
                }
            }

            // ===== ส่วนที่ 5: สีคงที่ (RGB) =====
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("สีคงที่ (RGB)", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.height(8.dp))

                    // กล่องแสดงตัวอย่างสี
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(60.dp)
                            .padding(8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Surface(
                            modifier = Modifier.fillMaxSize(),
                            color = Color(colorR / 255f, colorG / 255f, colorB / 255f),
                            shape = MaterialTheme.shapes.medium
                        ) {}
                        Text(
                            "R:${colorR.toInt()} G:${colorG.toInt()} B:${colorB.toInt()}",
                            color = if ((colorR + colorG + colorB) > 382) Color.Black else Color.White,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    // แถบเลื่อนสีแดง
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("R", modifier = Modifier.width(24.dp), color = Color.Red)
                        Slider(
                            value = colorR,
                            onValueChange = { colorR = it },
                            valueRange = 0f..255f,
                            steps = 254,
                            modifier = Modifier.weight(1f),
                            colors = SliderDefaults.colors(thumbColor = Color.Red, activeTrackColor = Color.Red)
                        )
                        Spacer(modifier = Modifier.width(2.dp))
                        Text("${colorR.toInt()}", modifier = Modifier.width(40.dp))
                    }

                    // แถบเลื่อนสีเขียว
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("G", modifier = Modifier.width(24.dp), color = Color.Green)
                        Slider(
                            value = colorG,
                            onValueChange = { colorG = it },
                            valueRange = 0f..255f,
                            steps = 254,
                            modifier = Modifier.weight(1f),
                            colors = SliderDefaults.colors(thumbColor = Color.Green, activeTrackColor = Color.Green)
                        )
                        Spacer(modifier = Modifier.width(2.dp))
                        Text("${colorG.toInt()}", modifier = Modifier.width(40.dp))
                    }

                    // แถบเลื่อนสีน้ำเงิน
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("B", modifier = Modifier.width(24.dp), color = Color.Blue)
                        Slider(
                            value = colorB,
                            onValueChange = { colorB = it },
                            valueRange = 0f..255f,
                            steps = 254,
                            modifier = Modifier.weight(1f),
                            colors = SliderDefaults.colors(thumbColor = Color.Blue, activeTrackColor = Color.Blue)
                        )
                        Spacer(modifier = Modifier.width(2.dp))
                        Text("${colorB.toInt()}", modifier = Modifier.width(40.dp))
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    // ปุ่มใช้สี (Logic อัปเดตแล้ว)
                    val scope = rememberCoroutineScope()

                    Button(
                        onClick = {
                            if (isConnected) {
                                val colorHigh = colorR.toInt()
                                val colorLow = (colorG.toInt() shl 8) or colorB.toInt()

                                // ใช้ scope.launch เพื่อเรียก suspend function (delay)
                                scope.launch {
                                    when (selectedModeIndex) {
                                        11 -> { // Static 1
                                            bleManager.sendWriteSingleReg(1, 11)
                                            delay(50.toDuration(DurationUnit.MILLISECONDS)) // รอ 50 มิลลิวินาที
                                            bleManager.sendWriteSingleReg(4, colorHigh)
                                            delay(50.toDuration(DurationUnit.MILLISECONDS))
                                            bleManager.sendWriteSingleReg(5, colorLow)
                                            Toast.makeText(context, "ตั้งค่าโหมดและสี Static 1 แล้ว!", Toast.LENGTH_SHORT).show()
                                        }
                                        12 -> { // Static 2
                                            bleManager.sendWriteSingleReg(1, 12)
                                            delay(50.toDuration(DurationUnit.MILLISECONDS))
                                            bleManager.sendWriteSingleReg(7, colorHigh)
                                            delay(50.toDuration(DurationUnit.MILLISECONDS))
                                            bleManager.sendWriteSingleReg(8, colorLow)
                                            Toast.makeText(context, "ตั้งค่าโหมดและสี Static 2 แล้ว!", Toast.LENGTH_SHORT).show()
                                        }
                                        else -> {
                                            Toast.makeText(context, "กรุณาเลือกโหมด Static 1 หรือ 2 ก่อน", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("ใช้สี")
                    }
                }
            }

            // ===== ส่วนที่ 6: ตอบสนองต่อเสียง =====
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("ตอบสนองต่อเสียง", style = MaterialTheme.typography.titleMedium)
                        Spacer(modifier = Modifier.weight(1f))
                        Switch(
                            checked = isAudioEnabled,
                            onCheckedChange = { checked ->
                                isAudioEnabled = checked
                                if (isConnected) {
                                    bleManager.sendWriteBitMask(0, 1, if (checked) 1 else 0)
                                }
                            }
                        )
                    }

                    if (isAudioEnabled) {
                        Spacer(modifier = Modifier.height(16.dp))

                        Text("ความไวเสียง: ${audioGain.toInt()}%", style = MaterialTheme.typography.bodyMedium)
                        Slider(value = audioGain, onValueChange = { audioGain = it }, valueRange = 0f..300f, steps = 300, modifier = Modifier.fillMaxWidth())

                        Spacer(modifier = Modifier.height(8.dp))

                        Text("เกณฑ์ตัดเสียงเงียบ: ${noiseFloor.toInt()}", style = MaterialTheme.typography.bodyMedium)
                        Slider(value = noiseFloor, onValueChange = { noiseFloor = it }, valueRange = 0f..500f, steps = 500, modifier = Modifier.fillMaxWidth())

                        Spacer(modifier = Modifier.height(8.dp))
                        Button(
                            onClick = {
                                if (isConnected) {
                                    bleManager.sendWriteSingleReg(10, audioGain.toInt())
                                    bleManager.sendWriteSingleReg(11, noiseFloor.toInt())
                                    Toast.makeText(context, "ตั้งค่าเสียงแล้ว!", Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("ตั้งค่าเสียง")
                        }
                    }
                }
            }

            // ===== ส่วนที่ 8: ค่า Realtime + VU Meter =====
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("ค่า Realtime", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.height(12.dp))

                    // VU Meter
                    Text("ระดับเสียง (ADC): ${(audioLevel.toFloat() / 4095f * 100f).toUInt()}%", style = MaterialTheme.typography.bodySmall)
                    Spacer(modifier = Modifier.height(4.dp))
                    VuMeter(level = audioLevel)

                    Spacer(modifier = Modifier.height(16.dp))

                    Row(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("โหมดปัจจุบัน", style = MaterialTheme.typography.bodySmall)
                            Text(
                                if (activeMode < MODE_NAMES.size) MODE_NAMES[activeMode] else "Unknown ($activeMode)",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text("เวลาทำงาน", style = MaterialTheme.typography.bodySmall)
                            Text(
                                "${"%02d".format(Locale.US, uptime / 3600)}:${"%02d".format(Locale.US, (uptime % 3600) / 60)}:${"%02d".format(Locale.US, (uptime % 3600) % 60)}",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }

            // ===== ส่วนที่ 7: บันทึกการตอบสนอง =====
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("บันทึกการตอบสนอง", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        responseText,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

// --- Helper Functions ---

private fun checkPermissionsAndRequest(
    context: android.content.Context,
    permissionLauncher: androidx.activity.result.ActivityResultLauncher<Array<String>>,
    onGranted: () -> Unit
) {
    val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT
        )
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    val notGranted = permissions.filter {
        ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
    }

    if (notGranted.isEmpty()) {
        onGranted()
    } else {
        permissionLauncher.launch(notGranted.toTypedArray())
    }
}

@SuppressLint("MissingPermission")
private fun startScanning(
    bleManager: BleManager,
    context: android.content.Context,
    onDeviceNameUpdate: (String) -> Unit
) {
    val bluetoothManager = context.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as BluetoothManager
    val bluetoothAdapter = bluetoothManager.adapter

    if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
        if (!bluetoothAdapter.isEnabled) {
            val enableBtIntent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
            (context as android.app.Activity).startActivityForResult(enableBtIntent, 1)
            onDeviceNameUpdate("กรุณาเปิด Bluetooth ก่อน")
            return
        }
    }

    onDeviceNameUpdate("กำลังสแกนหา LED-Strip-01...")
    bleManager.startScan()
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
                i < 18 -> Color(0xFF4CAF50) // เขียว
                i < 26 -> Color(0xFFFFEB3B) // เหลือง
                else -> Color(0xFFF44336)   // แดง
            }

            drawRect(
                color = if (isActive) color else Color.Gray.copy(alpha = 0.2f),
                topLeft = Offset(i * barWidth, 0f),
                size = Size(actualBarWidth, size.height)
            )
        }
    }
}