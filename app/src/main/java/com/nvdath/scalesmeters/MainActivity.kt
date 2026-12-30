package com.nvdath.scalesmeters

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import java.util.UUID
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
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
    var timeoutJob by remember { mutableStateOf<Job?>(null) }

    // เก็บข้อมูลล่าสุดสำหรับโหมดอ่านต่อเนื่อง (ตาชั่งครัว / เทอร์โมมิเตอร์)
    var latestContinuousReading by remember { mutableStateOf<BleReading?>(null) }
    var lastPacketTimeMs by remember { mutableLongStateOf(0L) }
    var lastAnnouncedBodyId by remember { mutableStateOf("") }
    var totalBlePackets by remember { mutableIntStateOf(0) }
    var activeGatt by remember { mutableStateOf<BluetoothGatt?>(null) }
    var isConnectingGatt by remember { mutableStateOf(false) }
    var activeGattProfile by remember { mutableStateOf("") }
    val pendingNotifyChars = remember { ArrayDeque<BluetoothGattCharacteristic>() }

    // เปิดหน้าจอค้างไว้ระหว่างกำลังสแกนหรือเชื่อมต่อเครื่องวัดระยะ ป้องกันนาฬิกาหลับกลางคัน
    DisposableEffect(isScanning, activeGatt, isConnectingGatt) {
        val window = (context as? Activity)?.window
        if (isScanning || activeGatt != null || isConnectingGatt) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    val bluetoothAdapter = remember {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    }

    fun vibrateSuccess() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.vibrate(VibrationEffect.createOneShot(250L, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {
        }
    }

    fun speakOut(message: String, autoCloseAfter: Boolean = false) {
        statusText = message
        view.announceForAccessibility(message)

        autoCloseJob?.cancel()
        if (autoCloseAfter) {
            autoCloseJob = coroutineScope.launch {
                delay(12000L)
                (context as? Activity)?.finish()
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun subscribeNextCharacteristic(gatt: BluetoothGatt) {
        val nextChar = pendingNotifyChars.removeFirstOrNull()
        if (nextChar == null) {
            vibrateSuccess()
            val readyMsg = if (activeGattProfile.equals("yuwellYhw6", ignoreCase = true)) {
                "พร้อมวัดอุณหภูมิ"
            } else {
                "พร้อมวัดระยะ"
            }
            speakOut(readyMsg)
            return
        }
        val cccd = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        gatt.setCharacteristicNotification(nextChar, true)
        val desc = nextChar.getDescriptor(cccd)
        if (desc != null) {
            val enableVal = if ((nextChar.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(desc, enableVal)
            } else {
                @Suppress("DEPRECATION")
                desc.value = enableVal
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(desc)
            }
        } else {
            subscribeNextCharacteristic(gatt)
        }
    }

    val gattCallback = remember {
        object : BluetoothGattCallback() {
            @SuppressLint("MissingPermission")
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    isConnectingGatt = false
                    timeoutJob?.cancel()
                    gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    isConnectingGatt = false
                    activeGatt = null
                    try { gatt.close() } catch (_: Exception) {}
                    speakOut("ตัดการเชื่อมต่อ")
                }
            }

            @SuppressLint("MissingPermission")
            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) return

                pendingNotifyChars.clear()

                // หากเป็นเครื่องวัดไข้ Yuwell YHW-6 ให้เจาะจงเปิดรับเฉพาะ 0x2A1C ใต้ 0x1809 ทันทีเพื่อความเร็วสูงสุด
                val htService = gatt.getService(UUID.fromString("00001809-0000-1000-8000-00805f9b34fb"))
                val tempChar = htService?.getCharacteristic(UUID.fromString("00002a1c-0000-1000-8000-00805f9b34fb"))
                if (tempChar != null) {
                    pendingNotifyChars.addLast(tempChar)
                    subscribeNextCharacteristic(gatt)
                    return
                }

                for (srv in gatt.services) {
                    for (ch in srv.characteristics) {
                        val canNotify = (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ||
                                        (ch.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                        if (canNotify) {
                            pendingNotifyChars.addLast(ch)
                        }
                    }
                }

                if (pendingNotifyChars.isNotEmpty()) {
                    subscribeNextCharacteristic(gatt)
                }
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                subscribeNextCharacteristic(gatt)
            }

            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION")
                val bytes = characteristic.value ?: return
                val uuidStr = characteristic.uuid.toString().lowercase()
                val reading = if (uuidStr.startsWith("00002a1c") || activeGattProfile.equals("yuwellYhw6", ignoreCase = true)) {
                    BlePayloadParser.parseYuwellYhw6Notification(bytes, "Yuwell YHW-6")
                } else {
                    BlePayloadParser.parseMileseeyM130Notification(bytes, "Mileseey M130")
                } ?: return

                if (reading.value > 0.0) {
                    speakOut(reading.toSpeechText(), autoCloseAfter = false)
                }
            }

            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
                val uuidStr = characteristic.uuid.toString().lowercase()
                val reading = if (uuidStr.startsWith("00002a1c") || activeGattProfile.equals("yuwellYhw6", ignoreCase = true)) {
                    BlePayloadParser.parseYuwellYhw6Notification(value, "Yuwell YHW-6")
                } else {
                    BlePayloadParser.parseMileseeyM130Notification(value, "Mileseey M130")
                } ?: return

                if (reading.value > 0.0) {
                    speakOut(reading.toSpeechText(), autoCloseAfter = false)
                }
            }
        }
    }

    val scanCallback = remember {
        object : ScanCallback() {
            @SuppressLint("MissingPermission")
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                totalBlePackets++
                val mac = result.device?.address?.uppercase()?.trim() ?: ""
                val advName = result.scanRecord?.deviceName ?: result.device?.name ?: ""
                val hasHealthThermometerUuid = result.scanRecord?.serviceUuids?.any {
                    it.uuid.toString().lowercase().startsWith("00001809")
                } == true

                val matchedGattDevice = configuredDevices.find {
                    it.mac.uppercase().trim() == mac &&
                    (it.profile.equals("mileseeyM130", ignoreCase = true) ||
                     it.profile.equals("yuwellYhw6", ignoreCase = true))
                }

                val isYuwellByUuid = hasHealthThermometerUuid || advName.contains("Yuwell", ignoreCase = true)
                val isM130ByName = advName.equals("M130", ignoreCase = true)

                if (matchedGattDevice != null || isYuwellByUuid || isM130ByName) {
                    if (!isConnectingGatt && activeGatt == null) {
                        isConnectingGatt = true
                        activeGattProfile = matchedGattDevice?.profile
                            ?: if (isYuwellByUuid) "yuwellYhw6" else "mileseeyM130"
                        try { bluetoothAdapter?.bluetoothLeScanner?.stopScan(this) } catch (_: Exception) {}
                        isScanning = false
                        activeGatt = result.device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
                    }
                    return
                }

                val reading = BlePayloadParser.parse(result, configuredDevices) ?: return

                if (reading.kind == DeviceKind.BODY) {
                    // โหมดตาชั่งน้ำหนักตัว: รอจนค่าเสถียรและไม่ซ้ำกับค่าเดิม -> สั่น + พูด + แสดงบนจอ 12 วิแล้วปิดแอป
                    if (reading.stable) {
                        val id = reading.measurementId.ifEmpty { "${reading.value}_${reading.unit}" }
                        if (id != lastAnnouncedBodyId) {
                            lastAnnouncedBodyId = id
                            bluetoothAdapter?.bluetoothLeScanner?.stopScan(this)
                            isScanning = false
                            repeatJob?.cancel()
                            timeoutJob?.cancel()
                            vibrateSuccess()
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
                        timeoutJob?.cancel()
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
        isConnectingGatt = false
        try {
            activeGatt?.disconnect()
            activeGatt?.close()
        } catch (_: Exception) {}
        activeGatt = null
        repeatJob?.cancel()
        timeoutJob?.cancel()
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
        totalBlePackets = 0
        BlePayloadParser.resetDiagnostics()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        isScanning = true
        val initialMsg = if (configuredDevices.isNotEmpty()) {
            "โหลดตั้งค่า ${configuredDevices.size} เครื่อง กำลังสแกน..."
        } else {
            "ไม่พบไฟล์ตั้งค่า กำลังสแกนทั่วไป..."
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

        // จับเวลา 60 วินาที หากยังอ่านค่าไม่ได้ให้หยุดสแกนและแจ้งรายงาน Debug บนหน้าจอ
        timeoutJob = coroutineScope.launch {
            delay(60000L)
            if (isScanning && latestContinuousReading == null) {
                stopBleScan()
                val report = "หมดเวลา 60 วิ | ตั้งค่า: ${configuredDevices.size} | BLE รวม: $totalBlePackets | ${BlePayloadParser.lastXiaomiDebugNote}"
                speakOut(report, autoCloseAfter = false)
            }
        }

        try {
            scanner.startScan(null, settings, scanCallback)
        } catch (e: Exception) {
            isScanning = false
            speakOut("เริ่มสแกนไม่สำเร็จ: ${e.message}")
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
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) {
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
