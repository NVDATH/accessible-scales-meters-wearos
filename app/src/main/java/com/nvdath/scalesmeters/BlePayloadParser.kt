package com.nvdath.scalesmeters

import android.bluetooth.le.ScanResult
import android.os.ParcelUuid
import android.util.Base64
import java.util.Locale

enum class DeviceKind {
    BODY,
    KITCHEN,
    THERMOMETER,
    DISTANCE
}

data class BleReading(
    val deviceName: String,
    val kind: DeviceKind,
    val value: Double,
    val unit: String,
    val stable: Boolean,
    val measurementId: String = "",
    val probes: List<Double?> = emptyList(),
    val heartRate: Int? = null
) {
    fun toSpeechText(): String {
        val formattedValue = if (value % 1.0 == 0.0) {
            String.format(Locale.US, "%.0f", value)
        } else {
            String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
        }

        return when (kind) {
            DeviceKind.BODY -> {
                val unitThai = when (unit) {
                    "kg" -> "กิโลกรัม"
                    "lb" -> "ปอนด์"
                    "jin" -> "จิน"
                    else -> unit
                }
                val hrPart = if (heartRate != null) " ชีพจร $heartRate ครั้งต่อนาที" else ""
                "$formattedValue $unitThai$hrPart"
            }
            DeviceKind.KITCHEN -> {
                val unitThai = if (unit == "g") "กรัม" else unit
                "$formattedValue $unitThai"
            }
            DeviceKind.THERMOMETER -> {
                val validProbes = probes.mapIndexedNotNull { idx, temp ->
                    if (temp != null) "หัววัด ${idx + 1} ${String.format(Locale.US, "%.1f", temp)} องศา" else null
                }
                if (validProbes.isNotEmpty()) {
                    validProbes.joinToString(" ")
                } else if (deviceName.contains("YHW", ignoreCase = true)) {
                    val exactVal = String.format(Locale.US, "%.2f", value)
                    val unitThai = if (unit.equals("F", ignoreCase = true)) "องศาฟาเรนไฮต์" else "องศาเซลเซียส"
                    "$exactVal $unitThai"
                } else {
                    "$formattedValue องศาเซลเซียส"
                }
            }
            DeviceKind.DISTANCE -> {
                if (unit.startsWith("ft_in:")) {
                    unit.removePrefix("ft_in:")
                } else {
                    val unitThai = when (unit.lowercase()) {
                        "m" -> "เมตร"
                        "mm" -> "มิลลิเมตร"
                        "ft" -> "ฟุต"
                        "in" -> "นิ้ว"
                        "m2", "m²" -> "ตารางเมตร"
                        "ft2", "ft²", "sq.ft" -> "ตารางฟุต"
                        "m3", "m³" -> "ลูกบาศก์เมตร"
                        "ft3", "ft³", "cu.ft" -> "ลูกบาศก์ฟุต"
                        else -> unit
                    }
                    "$formattedValue $unitThai"
                }
            }
        }
    }
}

object BlePayloadParser {

    fun parseMileseeyM130Notification(data: ByteArray, deviceName: String): BleReading? {
        if (data.isEmpty()) return null
        val hexRaw = data.joinToString(" ") { "%02X".format(it) }

        // ตัด byte 0x00 (\u0000) และช่องว่างหัวท้ายออก (เช่น "5.948ft\r\n\u0000" -> "5.948ft")
        val cleanBytes = data.takeWhile { it != 0.toByte() }.toByteArray()
        val ascii = String(cleanBytes, Charsets.UTF_8).trim()

        // 1. กรณีหน่วยผสม ฟุต+นิ้ว (เช่น 5'11.5" หรือ 5'11")
        val ftInMatch = Regex("""^(\d+)\s*'\s*(\d+(?:\.\d+)?)\s*"?$""").find(ascii)
        if (ftInMatch != null) {
            val feet = ftInMatch.groupValues[1].toDoubleOrNull() ?: 0.0
            val inches = ftInMatch.groupValues[2].toDoubleOrNull() ?: 0.0
            val totalInches = (feet * 12.0) + inches
            val speechPhrase = "${ftInMatch.groupValues[1]} ฟุต ${ftInMatch.groupValues[2]} นิ้ว"
            return BleReading(
                deviceName = deviceName,
                kind = DeviceKind.DISTANCE,
                value = totalInches.coerceAtLeast(0.001),
                unit = "ft_in:$speechPhrase",
                stable = true,
                measurementId = "$ascii ($hexRaw)"
            )
        }

        // 2. กรณีตัวเลขเดี่ยวตามด้วยหน่วยมาตรฐาน พื้นที่ หรือปริมาตร (m, ft, in, mm, m2, m², ft2, m3 ฯลฯ)
        val match = Regex("""^([+-]?\d+(?:\.\d+)?)\s*(m2|m²|ft2|ft²|sq\.ft|m3|m³|cu\.ft|m|ft|in|mm)$""", RegexOption.IGNORE_CASE).find(ascii)
        if (match != null) {
            val numVal = match.groupValues[1].toDoubleOrNull()
            val unitStr = match.groupValues[2].lowercase()
            if (numVal != null) {
                return BleReading(
                    deviceName = deviceName,
                    kind = DeviceKind.DISTANCE,
                    value = numVal,
                    unit = unitStr,
                    stable = true,
                    measurementId = "$ascii ($hexRaw)"
                )
            }
        }

        return BleReading(
            deviceName = deviceName,
            kind = DeviceKind.DISTANCE,
            value = 0.0,
            unit = "ข้อมูลดิบ $ascii",
            stable = true,
            measurementId = hexRaw
        )
    }

    fun parseYuwellYhw6Notification(data: ByteArray, deviceName: String): BleReading? {
        if (data.size < 4) return null

        // Flag bit 0: 0 = Celsius (°C), 1 = Fahrenheit (°F)
        val flags = data[0].toInt() and 0xFF
        val isFahrenheit = (flags and 0x01) != 0

        // อ่าน 3 bytes (ตำแหน่ง 1..3) แบบ Signed 24-bit Little-endian
        val b1 = data[1].toInt() and 0xFF
        val b2 = data[2].toInt() and 0xFF
        val b3 = data[3].toInt()
        val rawMantissa = (b3 shl 16) or (b2 shl 8) or b1

        val tempValue = rawMantissa / 100.0
        val unitStr = if (isFahrenheit) "F" else "C"
        val hexRaw = data.joinToString(" ") { "%02X".format(it) }

        return BleReading(
            deviceName = deviceName,
            kind = DeviceKind.THERMOMETER,
            value = tempValue,
            unit = unitStr,
            stable = true,
            measurementId = hexRaw
        )
    }

    private val UUID_MI_BEACON = ParcelUuid.fromString("0000fe95-0000-1000-8000-00805f9b34fb")
    private val UUID_MI_SCALE_V1 = ParcelUuid.fromString("0000181d-0000-1000-8000-00805f9b34fb")
    private val UUID_MI_SCALE_V2 = ParcelUuid.fromString("0000181b-0000-1000-8000-00805f9b34fb")

    private const val COMPANY_REFLEX = 0x10CA
    private const val OBJ_S200 = 0x4E16
    private const val OBJ_S400 = 0x6E16

    // เก็บสถานะสำหรับ Debug กรณีสแกนไม่สำเร็จ
    var fe95PacketCount = 0
    var lastXiaomiDebugNote = "ยังไม่พบสัญญาณ Xiaomi (fe95)"

    fun resetDiagnostics() {
        fe95PacketCount = 0
        lastXiaomiDebugNote = "ยังไม่พบสัญญาณ Xiaomi (fe95)"
    }

    fun parse(result: ScanResult, configuredDevices: List<DeviceConfig>): BleReading? {
        return try {
            val record = result.scanRecord ?: return null
            val mac = result.device?.address?.uppercase(Locale.US) ?: ""
            val matchedConfig = configuredDevices.find { it.mac.equals(mac, ignoreCase = true) }

            // เช็ก Xiaomi S200 / S400 โดยไม่ยึดติดกับ MAC โฆษณาภายนอก (รองรับ MAC Randomization)
            val fe95Data = record.getServiceData(UUID_MI_BEACON)
            if (fe95Data != null) {
                fe95PacketCount++
                val xiaomiConfigs = configuredDevices.filter { !it.bindKey.isNullOrBlank() }
                if (xiaomiConfigs.isEmpty()) {
                    lastXiaomiDebugNote = "เจอสัญญาณ fe95 แต่ไม่มี bindkey ใน devices.json"
                } else {
                    for (cfg in xiaomiConfigs) {
                        decodeXiaomiScale(fe95Data, cfg)?.let { return it }
                    }
                }
            }

            val v2Data = record.getServiceData(UUID_MI_SCALE_V2)
            if (v2Data != null) {
                decodeMiScaleV2(v2Data, matchedConfig?.name ?: "Mi Scale")?.let { return it }
            }
            val v1Data = record.getServiceData(UUID_MI_SCALE_V1)
            if (v1Data != null) {
                decodeMiScaleV1(v1Data, matchedConfig?.name ?: "Mi Scale")?.let { return it }
            }

            val reflexData = record.getManufacturerSpecificData(COMPANY_REFLEX)
            if (reflexData != null) {
                decodeReflex500g(reflexData, matchedConfig?.name ?: "ReFleX 500g")?.let { return it }
            }

            for (companyId in listOf(0x0000, 0x0001)) {
                val ibbqData = record.getManufacturerSpecificData(companyId)
                if (ibbqData != null && ibbqData.size == 12) {
                    decodeIbbq2(ibbqData, mac, matchedConfig)?.let { return it }
                }
            }

            null
        } catch (e: Exception) {
            lastXiaomiDebugNote = "Parser Error: ${e.javaClass.simpleName} (${e.message})"
            null
        }
    }

    private fun decodeXiaomiScale(data: ByteArray, config: DeviceConfig): BleReading? {
        if (data.size < 5) return null
        val keyBytes = parseBindKey(config.bindKey ?: return null)
        if (keyBytes.size != 16) {
            lastXiaomiDebugNote = "bindkey ยาว ${keyBytes.size} ไบต์ (ต้อง 16 ไบต์)"
            return null
        }

        val control = ((data[1].toInt() and 0xFF) shl 8) or (data[0].toInt() and 0xFF)
        if ((control and 0x48) != 0x48 || (control shr 12) < 4) {
            lastXiaomiDebugNote = "พบ fe95 อื่น (ctrl=0x${control.toString(16)})"
            return null
        }

        var start = 5
        var macBytes = hexToBytes(config.mac.replace(":", ""))
        if (macBytes.size != 6) {
            lastXiaomiDebugNote = "รูปแบบ MAC ใน JSON ไม่ถูกต้อง (${config.mac})"
            return null
        }

        if ((control and 0x10) != 0) {
            if (data.size < 11) return null
            macBytes = data.copyOfRange(5, 11).reversedArray()
            start = 11
            val configMac = hexToBytes(config.mac.replace(":", ""))
            if (!macBytes.contentEquals(configMac)) {
                val pktMacStr = macBytes.joinToString(":") { "%02X".format(it) }
                lastXiaomiDebugNote = "MAC ในแพ็กเก็ต ($pktMacStr) ไม่ตรงกับ JSON (${config.mac})"
                return null
            }
        }

        if ((control and 0x20) != 0 && data.size > start) {
            start += if ((data[start].toInt() and 0x20) != 0) 2 else 1
        }

        if (data.size < start + 10) return null

        val nonce = macBytes.reversedArray() +
                data.copyOfRange(2, 5) +
                data.copyOfRange(data.size - 7, data.size - 4)

        val cipherText = data.copyOfRange(start, data.size - 7)
        val tag = data.copyOfRange(data.size - 4, data.size)
        val aad = byteArrayOf(0x11)

        val plain = Aes128Ccm.decrypt(keyBytes, nonce, cipherText, tag, aad)
        if (plain == null) {
            lastXiaomiDebugNote = "เจอเครื่องชั่ง S400 แต่ถอดรหัสไม่ผ่าน (bindkey ผิด)"
            return null
        }
        lastXiaomiDebugNote = "ถอดรหัส S400 สำเร็จ กำลังรอค่าน้ำหนักเสถียร"

        var index = 0
        while (index + 3 <= plain.size) {
            val code = ((plain[index + 1].toInt() and 0xFF) shl 8) or (plain[index].toInt() and 0xFF)
            val len = plain[index + 2].toInt() and 0xFF
            val end = index + 3 + len
            if (end > plain.size) break
            val body = plain.copyOfRange(index + 3, end)
            index = end

            if (body.size != 9 || (code != OBJ_S200 && code != OBJ_S400)) continue

            val number = ((body[4].toInt() and 0xFF).toLong() shl 24) or
                    ((body[3].toInt() and 0xFF).toLong() shl 16) or
                    ((body[2].toInt() and 0xFF).toLong() shl 8) or
                    (body[1].toInt() and 0xFF).toLong()

            if (code == OBJ_S200) {
                if (number >= 200) {
                    return BleReading(
                        deviceName = config.name,
                        kind = DeviceKind.BODY,
                        value = number / 100.0,
                        unit = "kg",
                        stable = true,
                        measurementId = bytesToHex(body)
                    )
                }
                continue
            }

            val mass = (number and 0x7FFL).toInt()
            val heart = ((number shr 11) and 0x7FL).toInt()
            val weight = if (mass == 0x7FF) 0.0 else mass / 10.0

            if (weight >= 2.0) {
                val hr = if (heart in 1..126) heart + 50 else null
                return BleReading(
                    deviceName = config.name,
                    kind = DeviceKind.BODY,
                    value = weight,
                    unit = "kg",
                    stable = true,
                    measurementId = bytesToHex(body),
                    heartRate = hr
                )
            }
        }
        return null
    }

    private fun decodeMiScaleV2(data: ByteArray, name: String): BleReading? {
        if (data.size != 13) return null
        val flags = data[1].toInt() and 0xFF
        val pounds = (data[0].toInt() and 0x01) != 0
        val jin = (flags and 0x40) != 0
        return parseMiScaleRaw(flags, data.copyOfRange(11, 13), pounds, jin, data.copyOfRange(2, 9), name)
    }

    private fun decodeMiScaleV1(data: ByteArray, name: String): BleReading? {
        if (data.size != 10) return null
        val flags = data[0].toInt() and 0xFF
        val pounds = (flags and 0x01) != 0
        val jin = (flags and 0x10) != 0
        return parseMiScaleRaw(flags, data.copyOfRange(1, 3), pounds, jin, data.copyOfRange(3, 10), name)
    }

    private fun parseMiScaleRaw(
        flags: Int,
        raw: ByteArray,
        pounds: Boolean,
        jin: Boolean,
        stamp: ByteArray,
        name: String
    ): BleReading {
        val number = ((raw[1].toInt() and 0xFF) shl 8) or (raw[0].toInt() and 0xFF)
        val (value, unit) = when {
            jin -> Pair(number / 100.0, "jin")
            pounds -> Pair(number / 100.0, "lb")
            else -> Pair(number / 200.0, "kg")
        }
        val stable = ((flags and 0x20) != 0) && value >= 2.0
        return BleReading(
            deviceName = name,
            kind = DeviceKind.BODY,
            value = value,
            unit = unit,
            stable = stable,
            measurementId = bytesToHex(stamp)
        )
    }

    private fun decodeReflex500g(data: ByteArray, name: String): BleReading? {
        if (data.size != 17 || (data[0].toInt() and 0xFF) != 0x0F) return null
        var xorSum = 0
        for (i in 0 until data.size - 1) {
            xorSum = xorSum xor (data[i].toInt() and 0xFF)
        }
        if ((xorSum xor 0x10) != (data.last().toInt() and 0xFF)) return null

        val rawVal = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
        var value = rawVal / 100.0
        if ((data[1].toInt() and 0x80) != 0 && value != 0.0) {
            value = -value
        }
        val unit = if ((data[2].toInt() and 0xFF) == 0x02) "g" else ""
        val stable = (data[1].toInt() and 0x7F) == 0x05

        return BleReading(
            deviceName = name,
            kind = DeviceKind.KITCHEN,
            value = value,
            unit = unit,
            stable = stable
        )
    }

    private fun decodeIbbq2(data: ByteArray, mac: String, config: DeviceConfig?): BleReading? {
        val macBytes = hexToBytes(mac.replace(":", ""))
        if (macBytes.size == 6) {
            val payloadMac = data.copyOfRange(2, 8)
            if (!payloadMac.contentEquals(macBytes) && !payloadMac.contentEquals(macBytes.reversedArray())) {
                return null
            }
        }

        val probes = mutableListOf<Double?>()
        for (start in listOf(8, 10)) {
            val raw = ((data[start + 1].toInt()) shl 8) or (data[start].toInt() and 0xFF)
            val valid = raw != -10 && raw != -1 && raw in -400..3000
            probes.add(if (valid) raw / 10.0 else null)
        }

        val connected = probes.filterNotNull()
        return BleReading(
            deviceName = config?.name ?: "Inkbird iBBQ",
            kind = DeviceKind.THERMOMETER,
            value = connected.maxOrNull() ?: 0.0,
            unit = "C",
            stable = connected.isNotEmpty(),
            probes = probes
        )
    }

    private fun parseBindKey(rawKey: String): ByteArray {
        val clean = rawKey.trim()
        if (clean.length == 32 && clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return hexToBytes(clean)
        }
        return try {
            Base64.decode(clean, Base64.DEFAULT)
        } catch (_: Exception) {
            ByteArray(0)
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        if (clean.length % 2 != 0) return ByteArray(0)
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun bytesToHex(bytes: ByteArray): String {
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private object Aes128Ccm {
        private fun xtime(a: Int): Int {
            return if ((a and 0x80) != 0) ((a shl 1) xor 0x1B) and 0xFF else (a shl 1) and 0xFF
        }

        private val SBOX: IntArray = run {
            fun rotate(x: Int, n: Int): Int = ((x shl n) or (x ushr (8 - n))) and 0xFF
            val box = IntArray(256) { 0x63 }
            var p = 1
            var q = 1
            while (true) {
                p = p xor xtime(p)
                for (shift in intArrayOf(1, 2, 4)) {
                    q = (q xor (q shl shift)) and 0xFF
                }
                if ((q and 0x80) != 0) {
                    q = q xor 0x09
                }
                box[p] = q xor rotate(q, 1) xor rotate(q, 2) xor rotate(q, 3) xor rotate(q, 4) xor 0x63
                if (p == 1) break
            }
            box
        }

        private fun roundKeys(key: ByteArray): Array<IntArray> {
            val words = Array(44) { IntArray(4) }
            for (i in 0 until 4) {
                for (j in 0 until 4) {
                    words[i][j] = key[i * 4 + j].toInt() and 0xFF
                }
            }
            var rcon = 1
            for (i in 4 until 44) {
                val word = words[i - 1].copyOf()
                if (i % 4 == 0) {
                    val temp = word[0]
                    word[0] = SBOX[word[1]] xor rcon
                    word[1] = SBOX[word[2]]
                    word[2] = SBOX[word[3]]
                    word[3] = SBOX[temp]
                    rcon = xtime(rcon)
                }
                for (j in 0 until 4) {
                    words[i][j] = words[i - 4][j] xor word[j]
                }
            }
            return Array(11) { round ->
                IntArray(16) { idx -> words[round * 4 + idx / 4][idx % 4] }
            }
        }

        private fun encryptBlock(keys: Array<IntArray>, block: IntArray): IntArray {
            var state = IntArray(16) { i -> block[i] xor keys[0][i] }
            for (number in 1..10) {
                val sub = IntArray(16) { i -> SBOX[state[(i + 4 * (i % 4)) % 16]] }
                state = sub
                if (number < 10) {
                    val mixed = IntArray(16)
                    for (c in 0 until 16 step 4) {
                        val a0 = state[c]
                        val a1 = state[c + 1]
                        val a2 = state[c + 2]
                        val a3 = state[c + 3]
                        val total = a0 xor a1 xor a2 xor a3
                        mixed[c] = a0 xor total xor xtime(a0 xor a1)
                        mixed[c + 1] = a1 xor total xor xtime(a1 xor a2)
                        mixed[c + 2] = a2 xor total xor xtime(a2 xor a3)
                        mixed[c + 3] = a3 xor total xor xtime(a3 xor a0)
                    }
                    state = mixed
                }
                for (i in 0 until 16) {
                    state[i] = state[i] xor keys[number][i]
                }
            }
            return state
        }

        private fun intToBytesBig(value: Int, length: Int): IntArray {
            return IntArray(length) { i -> (value ushr (8 * (length - 1 - i))) and 0xFF }
        }

        fun decrypt(
            key: ByteArray,
            nonce: ByteArray,
            data: ByteArray,
            tag: ByteArray,
            aad: ByteArray
        ): ByteArray? {
            val keys = roundKeys(key)
            val q = 15 - nonce.size

            fun counter(i: Int): IntArray {
                val block = IntArray(16)
                block[0] = q - 1
                for (j in nonce.indices) block[1 + j] = nonce[j].toInt() and 0xFF
                val cnt = intToBytesBig(i, q)
                for (j in cnt.indices) block[1 + nonce.size + j] = cnt[j]
                return encryptBlock(keys, block)
            }

            val plain = ByteArray(data.size)
            for (start in data.indices step 16) {
                val stream = counter(start / 16 + 1)
                val end = minOf(start + 16, data.size)
                for (j in start until end) {
                    plain[j] = ((data[j].toInt() and 0xFF) xor stream[j - start]).toByte()
                }
            }

            val flags = (if (aad.isNotEmpty()) 0x40 else 0) or (((tag.size - 2) / 2) shl 3) or (q - 1)
            val blockList = mutableListOf<Int>()
            blockList.add(flags)
            nonce.forEach { blockList.add(it.toInt() and 0xFF) }
            intToBytesBig(plain.size, q).forEach { blockList.add(it) }

            if (aad.isNotEmpty()) {
                intToBytesBig(aad.size, 2).forEach { blockList.add(it) }
                aad.forEach { blockList.add(it.toInt() and 0xFF) }
                val rem = (2 + aad.size) % 16
                if (rem != 0) repeat(16 - rem) { blockList.add(0) }
            }

            plain.forEach { blockList.add(it.toInt() and 0xFF) }
            val plainRem = plain.size % 16
            if (plainRem != 0) repeat(16 - plainRem) { blockList.add(0) }

            var mac = IntArray(16)
            for (start in blockList.indices step 16) {
                val xored = IntArray(16) { j -> mac[j] xor blockList[start + j] }
                mac = encryptBlock(keys, xored)
            }

            val s0 = counter(0)
            for (i in tag.indices) {
                val expectedByte = (mac[i] xor s0[i]).toByte()
                if (expectedByte != tag[i]) return null
            }

            return plain
        }
    }
}
