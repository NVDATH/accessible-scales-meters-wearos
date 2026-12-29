package com.nvdath.scalesmeters

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                ScalesMetersScreen()
            }
        }
    }
}

@Composable
fun ScalesMetersScreen() {
    val context = LocalContext.current
    val view = LocalView.current
    val coroutineScope = rememberCoroutineScope()

    val configuredDevices = remember { ConfigLoader.loadDevices(context) }

    var statusText by remember { mutableStateOf("กำลังเตรียมสแกน...") }
    var isScanning by remember { mutableStateOf(false) }
    var autoCloseJob by remember { mutableStateOf<Job?>(null) }
    var repeatJob by remember { mutableStateOf<Job?>(null) }

    // เก็บข้อมูลล่าสุดสำหรับโหมดอ่านต่อเนื่อง (ตาชั่งครัว / เทอร์โมมิเตอร์)
    var latestContinuousReading by remember { mutableStateOf<BleReading?>(null) }
    var lastPacketTimeMs by remember { mutableLongStateOf(0L) }
    var lastAnnouncedBodyId by remember { mutableStateOf("") }

    val bluetoothAdapter = remember {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    }

    fun speakOut(message: String, autoCloseAfter: Boolean = false) {
        statusText = message
        view.announceForAccessibility(message)

        autoCloseJob?.cancel()
        if (autoCloseAfter) {
            autoCloseJob = coroutineScope.launch {
                delay(8000L)
                (context as? Activity)?.finish()
            }
        }
    }

    val scanCallback = remember {
        object : ScanCallback() {
            @SuppressLint("MissingPermission")
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val reading = BlePayloadParser.parse(result, configuredDevices) ?: return

                if (reading.kind == DeviceKind.BODY) {
                    // โหมดตาชั่งน้ำหนักตัว: รอจนค่าเสถียรและไม่ซ้ำกับค่าเดิม แล้วพูดครั้งเดียว + ปิดแอป
                    if (reading.stable) {
                        val id = reading.measurementId.ifEmpty { "${reading.value}_${reading.unit}" }
                        if (id != lastAnnouncedBodyId) {
                            lastAnnouncedBodyId = id
                            bluetoothAdapter?.bluetoothLeScanner?.stopScan(this)
                            isScanning = false
                            repeatJob?.cancel()
                            speakOut(reading.toSpeechText(), autoCloseAfter = true)
                        }
                    }
                } else {
                    // โหมดตาชั่งครัว / เทอร์โมมิเตอร์: อัปเดตค่าล่าสุดและอ่านทันทีในครั้งแรก
                    val isFirstPacket = (latestContinuousReading == null)
                    latestContinuousReading = reading
                    lastPacketTimeMs = System.currentTimeMillis()
                    statusText = reading.toSpeechText()

                    if (isFirstPacket) {
                        view.announceForAccessibility(reading.toSpeechText())
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun stopBleScan() {
        if (isScanning) {
            try {
                bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
            } catch (_: Exception) {
            }
            isScanning = false
        }
        repeatJob?.cancel()
    }

    @SuppressLint("MissingPermission")
    fun startBleScan() {
        val scanner = bluetoothAdapter?.bluetoothLeScanner
        if (scanner == null || bluetoothAdapter?.isEnabled != true) {
            speakOut("กรุณาเปิดบลูทูธก่อนใช้งาน")
            return
        }

        stopBleScan()
        autoCloseJob?.cancel()
        latestContinuousReading = null
        lastAnnouncedBodyId = ""

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        isScanning = true
        val initialMsg = if (configuredDevices.isNotEmpty()) {
            "กำลังรอรับค่าจากอุปกรณ์..."
        } else {
            "กำลังสแกนเครื่องชั่งและมิเตอร์..."
        }
        speakOut(initialMsg)

        // ลูปอ่านซ้ำทุกๆ 5 วินาที สำหรับตาชั่งครัว / เทอร์โมมิเตอร์
        repeatJob = coroutineScope.launch {
            while (true) {
                delay(5000L)
                val current = latestContinuousReading
                val ageMs = System.currentTimeMillis() - lastPacketTimeMs
                if (current != null && ageMs < 6000L) {
                    val text = current.toSpeechText()
                    statusText = text
                    view.announceForAccessibility(text)
                }
            }
        }

        try {
            scanner.startScan(null, settings, scanCallback)
        } catch (e: Exception) {
            isScanning = false
            speakOut("เริ่มสแกนไม่สำเร็จ แตะหน้าจอเพื่อลองใหม่")
        }
    }

    val requiredPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.values.all { it }
        if (allGranted) {
            startBleScan()
        } else {
            speakOut("กรุณาอนุญาตสิทธิ์บลูทูธในตั้งค่า")
        }
    }

    fun checkPermissionAndScan() {
        val missing = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startBleScan()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    // เริ่มสแกนอัตโนมัติเมื่อเปิดแอป และหยุดสแกนเมื่อปิดแอป
    LaunchedEffect(Unit) {
        checkPermissionAndScan()
    }

    DisposableEffect(Unit) {
        onDispose {
            stopBleScan()
            autoCloseJob?.cancel()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .semantics {
                role = Role.Button
                contentDescription = "$statusText แตะ 2 ครั้งเพื่อสแกนใหม่"
            }
            .clickable {
                checkPermissionAndScan()
            }
            .padding(16.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = statusText,
            color = Color.White,
            fontSize = 18.sp,
            textAlign = TextAlign.Center
        )
    }
}
