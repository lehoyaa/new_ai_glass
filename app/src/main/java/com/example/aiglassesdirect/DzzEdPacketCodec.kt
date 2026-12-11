package com.example.aiglassesdirect

import java.io.ByteArrayOutputStream
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.TimeZone
import kotlin.math.min

/**
 * DZZ v1.2.0 Jieli/Allwinner 0xED Packet Codec, CRC8, Multi-Packet Fragmentation,
 * JieliBluetoothAccept Reassembler, and All KeyCommand Payload Models.
 */
object DzzProtocolSpec {
    const val HEADER_BYTE: Byte = 0xED.toByte() // -19
    const val FLAG_OK: Byte = 0x40.toByte() // 64
    const val FLAG_HAS_NEXT: Byte = 0x80.toByte() // -128
    const val FLAG_OK_HAS_NEXT: Byte = 0xC0.toByte() // -64
    const val MAX_PAYLOAD_PER_PACKET = 192
    const val DEFAULT_RECORD_PACKET_HINT = 40
}

object KeyCommand {
    // 10-step initDevice() & device config
    const val SET_SYSTEM = 4097
    const val SET_TIME_ZONE = 4098
    const val GET_BATTERY_INFO = 4099
    const val GET_FIRMWARE_INFO = 4100
    const val SET_VIDEO_CONFIG = 4110
    const val GET_VIDEO_CONFIG = 4111
    const val SET_AUDIO_CONFIG = 4112
    const val GET_AUDIO_CONFIG = 4113

    // Media, AI Intent & Opus Audio Stream
    const val MEDIA_CHANGES = 4611
    const val REQUEST_AI = 4612
    const val RECORD_CONTROL = 4613
    const val RECORD_DATA = 4614
    const val STOP_RECORD = 4615
    const val RESUME_RECORD = 4616
    const val AI_INTENT = 4618
    const val INTENT_IMAGE_DATA = 4619
    const val GET_MEDIA_TRIGGER = 4621
    const val SET_MEDIA_TRIGGER = 4622

    // Experimental / Hardware Self-Test Slots
    const val TEST_SPEAKER = 4872
    const val TEST_FLASHLIGHT = 4875

    // Allwinner Wi-Fi & Media Server
    const val ALLWINNER_ENTER_WIFI_MODE = 5121
    const val ALLWINNER_EXIT_WIFI_MODE = 5122
    const val ALLWINNER_WIFI_OPEN_RESULT = 5123
    const val ALLWINNER_MEDIA_SERVICE_INFO = 5124
    const val ALLWINNER_FUNCTION_STATE = 5130
    const val ALLWINNER_CLEAR_ALBUM_RESOURCES = 5131
    const val ALLWINNER_RESOURCE_DOWNLOADED = 5132

    // Low battery / Mic / AI Close
    const val GET_LOW_BATTERY_LIMIT = 5380
    const val CLOSE_AI_CONVERSATION = 5382
    const val GET_MIC_TYPE = 5383

    fun nameOf(code: Int): String = when (code) {
        SET_SYSTEM -> "SetSystem"
        SET_TIME_ZONE -> "SetTimeZone"
        GET_BATTERY_INFO -> "GetBatteryInfo"
        GET_FIRMWARE_INFO -> "GetFirmwareInfo"
        SET_VIDEO_CONFIG -> "SetVideoConfig"
        GET_VIDEO_CONFIG -> "GetVideoConfig"
        SET_AUDIO_CONFIG -> "SetAudioConfig"
        GET_AUDIO_CONFIG -> "GetAudioConfig"
        MEDIA_CHANGES -> "MediaChanges"
        REQUEST_AI -> "RequestAI"
        RECORD_CONTROL -> "RecordControl"
        RECORD_DATA -> "RecordData"
        STOP_RECORD -> "StopRecord"
        RESUME_RECORD -> "ResumeRecord"
        AI_INTENT -> "AIIntent"
        INTENT_IMAGE_DATA -> "IntentImageData"
        GET_MEDIA_TRIGGER -> "GetMediaTrigger"
        SET_MEDIA_TRIGGER -> "SetMediaTrigger"
        TEST_SPEAKER -> "TestSpeaker"
        TEST_FLASHLIGHT -> "TestFlashlight"
        ALLWINNER_ENTER_WIFI_MODE -> "AllwinnerEnterWifiMode"
        ALLWINNER_EXIT_WIFI_MODE -> "AllwinnerExitWifiMode"
        ALLWINNER_WIFI_OPEN_RESULT -> "AllwinnerWifiOpenResult"
        ALLWINNER_MEDIA_SERVICE_INFO -> "AllwinnerMediaServiceInfo"
        ALLWINNER_FUNCTION_STATE -> "AllwinnerFunctionState"
        ALLWINNER_CLEAR_ALBUM_RESOURCES -> "AllwinnerClearAlbumResources"
        ALLWINNER_RESOURCE_DOWNLOADED -> "AllwinnerResourceDownloaded"
        GET_LOW_BATTERY_LIMIT -> "GetLowBatteryLimit"
        CLOSE_AI_CONVERSATION -> "CloseAiConversation"
        GET_MIC_TYPE -> "GetMicType"
        else -> "Cmd($code)"
    }
}

enum class MediaTaskType(val value: Int) {
    NONE(0), Photo(1), Video(2), Audio(3), Recognize(4), AI(5);
    companion object {
        fun from(v: Int): MediaTaskType = entries.firstOrNull { it.value == v } ?: NONE
    }
}

enum class MediaTaskStatus(val value: Int) {
    Idle(0), Working(1), Processing(2), Busy(3), MemoryFull(255);
    companion object {
        fun from(v: Int): MediaTaskStatus = entries.firstOrNull { it.value == v } ?: Idle
    }
}

enum class AllwinnerWifiFunction(val value: Int) {
    FileSync(0), Ota(1), Live(2), Unknown(255);
    companion object {
        fun from(v: Int): AllwinnerWifiFunction = entries.firstOrNull { it.value == v } ?: Unknown
    }
}

enum class AllwinnerWifiMode(val value: Int) {
    AP(0), P2P(1), STA(2), Unknown(255);
    companion object {
        fun from(v: Int): AllwinnerWifiMode = entries.firstOrNull { it.value == v } ?: Unknown
    }
}

enum class RequestAiResp(val value: Int) {
    Allow(0), ServiceNotLaunch(1), ServiceFailure(2), BTRequired(3);
    companion object {
        fun from(v: Int): RequestAiResp = entries.firstOrNull { it.value == v } ?: ServiceFailure
    }
}

enum class AiIntentType(val value: Int) {
    Unknown(0), VisualQA(1), PhotoRecognition(2), AudioRecord(3), VideoRecord(4);
    companion object {
        fun from(v: Int): AiIntentType = entries.firstOrNull { it.value == v } ?: Unknown
    }
}

enum class RecordControlState(val value: Int) {
    Start(0), Recording(1), Stop(2), Cancel(3);
    companion object {
        fun from(v: Int): RecordControlState = entries.firstOrNull { it.value == v } ?: Stop
    }
}

enum class TimeFormat(val value: Int) { Format24H(0), Format12H(1) }

data class YsManufacturerInfo(val bid: Int, val pid: Int, val flag: Int, val btMac: String)
data class BatteryInfo(val level: Int, val state: Int)
data class FirmwareInfo(val version: String, val platform: Int, val funcLenHint: Int, val functionData: ByteArray)
data class MediaChanges(val photos: Int, val videos: Int, val records: Int)
data class MediaTriggerState(val taskType: MediaTaskType, val taskStatus: MediaTaskStatus)
data class WifiOpenResult(val result: Int, val function: AllwinnerWifiFunction, val mode: AllwinnerWifiMode) {
    val isSuccess: Boolean get() = result == 0
}
data class MediaServiceInfo(
    val rawUrl: String,
    val protocol: String,
    val host: String,
    val port: Int,
    val path: String,
    val mediaConfigUrl: String,
)
data class WifiExitResult(val functionState: Int, val exitState: Int) {
    val isSuccess: Boolean get() = exitState == 0
}
data class IntentImageData(
    val opOrResult: Int,
    val imageFormat: Int,
    val width: Int,
    val height: Int,
    val imageSize: Int,
    val imageBody: ByteArray,
)
data class RecordDataFrame(val index: Int, val length: Int, val opusFrame: ByteArray)

/**
 * CRC8 over bodyData (keyCommand 2B BE + packData):
 * init = 0xFF, LSB-first shift right (ushr 1), XOR 0xB8 when LSB == 1.
 */
object Crc8Dzz {
    fun compute(bodyData: ByteArray): Int {
        var crc = 0xFF
        for (b in bodyData) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) {
                crc = if ((crc and 0x01) != 0) {
                    (crc ushr 1) xor 0xB8
                } else {
                    crc ushr 1
                }
            }
        }
        return crc and 0xFF
    }
}

data class EncodedEdPacket(
    val bytes: ByteArray,
    val index: Int,
    val flag: Int,
    val crc8: Int,
    val length: Int,
    val keyCommand: Int,
    val hasNext: Boolean,
)

/**
 * CMDMaker: builds single or >192B multi-packet 0xED frames.
 */
class CMDMaker {
    private var seqIndex = 0

    @Synchronized
    fun nextIndex(): Int {
        val current = seqIndex and 0xFF
        seqIndex = (seqIndex + 1) and 0xFF
        return current
    }

    fun makeOnePacket(
        keyCommand: Int,
        packData: ByteArray = ByteArray(0),
        hasNext: Boolean = false,
        explicitIndex: Int? = null,
    ): EncodedEdPacket {
        val bodyData = ByteArray(2 + packData.size)
        bodyData[0] = ((keyCommand ushr 8) and 0xFF).toByte()
        bodyData[1] = (keyCommand and 0xFF).toByte()
        if (packData.isNotEmpty()) {
            System.arraycopy(packData, 0, bodyData, 2, packData.size)
        }

        val index = (explicitIndex ?: nextIndex()) and 0xFF
        val flag = if (hasNext) DzzProtocolSpec.FLAG_OK_HAS_NEXT else DzzProtocolSpec.FLAG_OK
        val crc = Crc8Dzz.compute(bodyData)
        val length = bodyData.size

        val frame = ByteArray(6 + length)
        frame[0] = DzzProtocolSpec.HEADER_BYTE
        frame[1] = flag
        frame[2] = index.toByte()
        frame[3] = crc.toByte()
        frame[4] = ((length ushr 8) and 0xFF).toByte()
        frame[5] = (length and 0xFF).toByte()
        System.arraycopy(bodyData, 0, frame, 6, length)

        return EncodedEdPacket(
            bytes = frame,
            index = index,
            flag = flag.toInt() and 0xFF,
            crc8 = crc,
            length = length,
            keyCommand = keyCommand and 0xFFFF,
            hasNext = hasNext,
        )
    }

    fun makePackets(
        keyCommand: Int,
        packData: ByteArray = ByteArray(0),
        maxPayload: Int = DzzProtocolSpec.MAX_PAYLOAD_PER_PACKET,
    ): List<EncodedEdPacket> {
        if (packData.size <= maxPayload) {
            return listOf(makeOnePacket(keyCommand, packData, hasNext = false))
        }
        val out = mutableListOf<EncodedEdPacket>()
        var offset = 0
        while (offset < packData.size) {
            val end = min(offset + maxPayload, packData.size)
            val chunk = packData.copyOfRange(offset, end)
            val hasNext = end < packData.size
            out.add(makeOnePacket(keyCommand, chunk, hasNext = hasNext))
            offset = end
        }
        return out
    }
}

data class AcceptedEdPacket(
    val keyCommand: Int,
    val flag: Int,
    val index: Int,
    val crc8: Int,
    val crcValid: Boolean,
    val payload: ByteArray,
    val packetCount: Int,
    val rawHeaderHex: String,
)

/**
 * JieliBluetoothAccept: RX 0xED stream parser & multi-packet (flag & 0x80) packPool reassembler.
 */
class JieliBluetoothAccept(private val timeoutMs: Long = 5_000L) {
    private class ReceivingPack(
        val flag: Int,
        val index: Int,
        val crc8: Int,
        val expectedBodyLength: Int,
        val commandKey: Int,
        val rawHeaderHex: String,
    ) {
        val payloadStream = ByteArrayOutputStream()
        val isFullPack: Boolean get() = expectedBodyLength == payloadStream.size() + 2
    }

    private var receivingPack: ReceivingPack? = null
    private val packPool = mutableListOf<ByteArray>()
    private var poolCommandKey: Int? = null
    private var lastUpdatedMs: Long = 0L

    @Synchronized
    fun reset() {
        receivingPack = null
        packPool.clear()
        poolCommandKey = null
        lastUpdatedMs = 0L
    }

    @Synchronized
    fun feed(chunk: ByteArray, nowMs: Long = System.currentTimeMillis()): List<AcceptedEdPacket> {
        if (chunk.isEmpty()) return emptyList()
        if (lastUpdatedMs > 0L && nowMs - lastUpdatedMs > timeoutMs) {
            reset()
        }
        lastUpdatedMs = nowMs

        val dispatched = mutableListOf<AcceptedEdPacket>()
        var offset = 0

        while (offset < chunk.size) {
            if (receivingPack == null) {
                if (chunk[offset] != DzzProtocolSpec.HEADER_BYTE) {
                    offset++
                    continue
                }
                if (chunk.size - offset < 8) break
                val flag = chunk[offset + 1].toInt() and 0xFF
                if ((flag and 0x40) == 0) {
                    offset++
                    continue
                }
                val index = chunk[offset + 2].toInt() and 0xFF
                val crc8 = chunk[offset + 3].toInt() and 0xFF
                val length = ((chunk[offset + 4].toInt() and 0xFF) shl 8) or (chunk[offset + 5].toInt() and 0xFF)
                val cmdKey = ((chunk[offset + 6].toInt() and 0xFF) shl 8) or (chunk[offset + 7].toInt() and 0xFF)
                if (length < 2) {
                    offset++
                    continue
                }
                val expectedPayload = length - 2
                val available = chunk.size - (offset + 8)
                val take = min(expectedPayload, available)
                val hex = chunk.copyOfRange(offset, offset + 8 + min(take, 24)).toHexString()
                val rp = ReceivingPack(flag, index, crc8, length, cmdKey, hex)
                if (take > 0) rp.payloadStream.write(chunk, offset + 8, take)
                receivingPack = rp
                offset += 8 + take
            } else {
                val rp = receivingPack!!
                val remaining = (rp.expectedBodyLength - 2) - rp.payloadStream.size()
                val take = min(remaining, chunk.size - offset)
                if (take > 0) {
                    rp.payloadStream.write(chunk, offset, take)
                    offset += take
                }
            }

            val rp = receivingPack
            if (rp != null && rp.isFullPack) {
                receivingPack = null
                val payloadBytes = rp.payloadStream.toByteArray()
                val body = ByteArray(2 + payloadBytes.size)
                body[0] = ((rp.commandKey ushr 8) and 0xFF).toByte()
                body[1] = (rp.commandKey and 0xFF).toByte()
                System.arraycopy(payloadBytes, 0, body, 2, payloadBytes.size)
                val crcValid = Crc8Dzz.compute(body) == rp.crc8

                val hasNext = (rp.flag and 0x80) != 0
                if (hasNext) {
                    if (poolCommandKey != null && poolCommandKey != rp.commandKey) {
                        packPool.clear()
                    }
                    poolCommandKey = rp.commandKey
                    packPool.add(payloadBytes)
                    lastUpdatedMs = nowMs // extend wait timer
                } else {
                    val merged = ByteArrayOutputStream()
                    val count = if (poolCommandKey == null || poolCommandKey == rp.commandKey) {
                        packPool.forEach { merged.write(it) }
                        packPool.size + 1
                    } else 1
                    merged.write(payloadBytes)
                    packPool.clear()
                    poolCommandKey = null

                    dispatched.add(
                        AcceptedEdPacket(
                            keyCommand = rp.commandKey,
                            flag = rp.flag,
                            index = rp.index,
                            crc8 = rp.crc8,
                            crcValid = crcValid,
                            payload = merged.toByteArray(),
                            packetCount = count,
                            rawHeaderHex = rp.rawHeaderHex,
                        )
                    )
                }
            }
        }
        return dispatched
    }
}

object DzzPayloads {
    fun encodeSetSystem(deviceId: String, langCode: String = "ko", deviceType: Int = 1): ByteArray {
        val idBytes = deviceId.toByteArray(StandardCharsets.US_ASCII).take(64).toByteArray()
        val langBytes = langCode.toByteArray(StandardCharsets.US_ASCII).take(16).toByteArray()
        return ByteArrayOutputStream().apply {
            write(deviceType and 0xFF)
            write(idBytes.size and 0xFF)
            write(idBytes)
            write(langBytes.size and 0xFF)
            write(langBytes)
        }.toByteArray()
    }

    fun encodeSetTimeZone(
        epochSec: Long = System.currentTimeMillis() / 1000L,
        tzHourOffset: Int = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 3_600_000,
        format: TimeFormat = TimeFormat.Format24H,
    ): ByteArray = byteArrayOf(
        ((epochSec ushr 24) and 0xFF).toByte(),
        ((epochSec ushr 16) and 0xFF).toByte(),
        ((epochSec ushr 8) and 0xFF).toByte(),
        (epochSec and 0xFF).toByte(),
        (tzHourOffset and 0xFF).toByte(),
        (format.value and 0xFF).toByte(),
    )

    fun encodeDurationBE(seconds: Int): ByteArray = byteArrayOf(
        ((seconds ushr 8) and 0xFF).toByte(),
        (seconds and 0xFF).toByte(),
    )

    fun encodeSetMediaTrigger(task: MediaTaskType, enabled: Boolean): ByteArray =
        byteArrayOf(task.value.toByte(), if (enabled) 1 else 0)

    fun encodeRequestAi(resp: RequestAiResp, vad: Int = 1): ByteArray =
        byteArrayOf(resp.value.toByte(), (vad and 0xFF).toByte())

    fun encodeRecordControl(
        state: RecordControlState,
        packetHint: Int = DzzProtocolSpec.DEFAULT_RECORD_PACKET_HINT,
    ): ByteArray = byteArrayOf(state.value.toByte(), (packetHint and 0xFF).toByte())

    /**
     * AllwinnerEnterWifiMode(5121): [function 1B][mode 1B][channel 1B][ssid 32B padded][password 32B padded]
     */
    fun encodeEnterWifiMode(
        function: AllwinnerWifiFunction = AllwinnerWifiFunction.FileSync,
        mode: AllwinnerWifiMode = AllwinnerWifiMode.AP,
        channel: Int = 6,
        ssid: String,
        password: String,
    ): ByteArray {
        val out = ByteArray(67)
        out[0] = function.value.toByte()
        out[1] = mode.value.toByte()
        out[2] = (channel and 0xFF).toByte()
        val ssidBytes = ssid.toByteArray(StandardCharsets.US_ASCII)
        val passBytes = password.toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(ssidBytes, 0, out, 3, min(ssidBytes.size, 32))
        System.arraycopy(passBytes, 0, out, 35, min(passBytes.size, 32))
        return out
    }

    fun encodeResourceDownloaded(fileName: String): ByteArray {
        val bytes = fileName.toByteArray(StandardCharsets.US_ASCII).take(200).toByteArray()
        return ByteArray(1 + bytes.size).apply {
            this[0] = bytes.size.toByte()
            System.arraycopy(bytes, 0, this, 1, bytes.size)
        }
    }

    fun parseYsInfo(manufacturerId: Int, data: ByteArray): YsManufacturerInfo? {
        if (manufacturerId == DirectDeviceConfig.MANUFACTURER_ID_YS_INFO && data.size >= 11) {
            val bid = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
            val pid = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
            val flag = data[4].toInt() and 0xFF
            val mac = data.copyOfRange(5, 11).joinToString(":") { "%02X".format(it) }
            return YsManufacturerInfo(bid, pid, flag, mac)
        }
        return null
    }

    fun parseMac65535(data: ByteArray): String? =
        if (data.size >= 6) data.copyOfRange(0, 6).joinToString(":") { "%02X".format(it) } else null

    fun decodeBatteryInfo(payload: ByteArray): BatteryInfo? =
        if (payload.size >= 2) BatteryInfo(payload[0].toInt() and 0xFF, payload[1].toInt() and 0xFF) else null

    fun decodeFirmwareInfo(payload: ByteArray): FirmwareInfo? {
        if (payload.size < 2) return null
        val verLen = payload[0].toInt() and 0xFF
        if (payload.size < 1 + verLen + 1) return null
        val ver = String(payload, 1, verLen, StandardCharsets.US_ASCII)
        val platIdx = 1 + verLen
        val platform = payload[platIdx].toInt() and 0xFF
        var funcLenHint = 0
        var funcData = ByteArray(0)
        if (payload.size >= platIdx + 3) {
            funcLenHint = ((payload[platIdx + 1].toInt() and 0xFF) shl 8) or (payload[platIdx + 2].toInt() and 0xFF)
            val byteLen = (funcLenHint + 1) / 2
            val start = platIdx + 3
            val end = min(payload.size, start + byteLen)
            funcData = payload.copyOfRange(start, end)
        }
        return FirmwareInfo(ver, platform, funcLenHint, funcData)
    }

    fun decodeMediaChanges(payload: ByteArray): MediaChanges? {
        if (payload.size < 6) return null
        val p = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        val v = ((payload[2].toInt() and 0xFF) shl 8) or (payload[3].toInt() and 0xFF)
        val r = ((payload[4].toInt() and 0xFF) shl 8) or (payload[5].toInt() and 0xFF)
        return MediaChanges(p, v, r)
    }

    fun decodeMediaTrigger(payload: ByteArray): MediaTriggerState? =
        if (payload.size >= 2) {
            MediaTriggerState(
                MediaTaskType.from(payload[0].toInt() and 0xFF),
                MediaTaskStatus.from(payload[1].toInt() and 0xFF),
            )
        } else null

    fun decodeWifiOpenResult(payload: ByteArray): WifiOpenResult? {
        if (payload.isEmpty()) return null
        val res = payload[0].toInt() and 0xFF
        val fn = if (payload.size >= 2) AllwinnerWifiFunction.from(payload[1].toInt() and 0xFF) else AllwinnerWifiFunction.Unknown
        val mode = if (payload.size >= 3) AllwinnerWifiMode.from(payload[2].toInt() and 0xFF) else AllwinnerWifiMode.Unknown
        return WifiOpenResult(res, fn, mode)
    }

    fun decodeMediaServiceInfo(payload: ByteArray): MediaServiceInfo? {
        if (payload.size < 2) return null
        val urlLen = payload[0].toInt() and 0xFF
        val rawUrl = String(payload, 1, min(urlLen, payload.size - 1), StandardCharsets.US_ASCII).trim()
        if (rawUrl.isEmpty()) return null
        val normalized = if (rawUrl.startsWith("http://", true) || rawUrl.startsWith("https://", true)) rawUrl else "http://$rawUrl"
        return runCatching {
            val u = URL(normalized)
            val proto = u.protocol.ifEmpty { "http" }
            val host = u.host
            val port = if (u.port > 0) u.port else if (proto.equals("https", true)) 443 else 80
            val path = u.path.ifEmpty { "/" }
            val prefix = "$proto://$host" + if ((proto == "http" && port == 80) || (proto == "https" && port == 443)) "" else ":$port"
            val cleanPath = if (path.endsWith("/")) path else "$path/"
            val manifest = if (path.endsWith("media.config")) "$prefix$path" else "${prefix}${cleanPath}media.config"
            MediaServiceInfo(rawUrl, proto, host, port, path, manifest)
        }.getOrNull()
    }

    fun decodeWifiExitResult(payload: ByteArray): WifiExitResult? =
        if (payload.size >= 2) WifiExitResult(payload[0].toInt() and 0xFF, payload[1].toInt() and 0xFF) else null

    fun decodeIntentImageData(payload: ByteArray): IntentImageData? {
        if (payload.size < 10) return null
        val op = payload[0].toInt() and 0xFF
        val fmt = payload[1].toInt() and 0xFF
        val w = ((payload[2].toInt() and 0xFF) shl 8) or (payload[3].toInt() and 0xFF)
        val h = ((payload[4].toInt() and 0xFF) shl 8) or (payload[5].toInt() and 0xFF)
        val size = ((payload[6].toInt() and 0xFF) shl 24) or
            ((payload[7].toInt() and 0xFF) shl 16) or
            ((payload[8].toInt() and 0xFF) shl 8) or
            (payload[9].toInt() and 0xFF)
        val end = min(payload.size, 10 + size)
        return IntentImageData(op, fmt, w, h, size, payload.copyOfRange(10, end))
    }

    fun decodeRecordData(payload: ByteArray): RecordDataFrame? {
        if (payload.size < 3) return null
        val idx = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        val len = payload[2].toInt() and 0xFF
        val end = min(payload.size, 3 + len)
        return RecordDataFrame(idx, len, payload.copyOfRange(3, end))
    }
}

fun ByteArray.toHexString(maxLen: Int = 48): String {
    val shown = if (size > maxLen) copyOfRange(0, maxLen) else this
    val hex = shown.joinToString(" ") { "%02X".format(it) }
    return if (size > maxLen) "$hex ... (+${size - maxLen}B)" else hex
}

fun String.hexToByteArray(): ByteArray {
    val clean = filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    if (clean.isEmpty()) return ByteArray(0)
    val even = if (clean.length % 2 == 1) "0$clean" else clean
    return ByteArray(even.length / 2) { i ->
        even.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
}
