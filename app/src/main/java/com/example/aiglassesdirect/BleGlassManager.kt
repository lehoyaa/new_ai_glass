package com.example.aiglassesdirect

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.provider.Settings
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ScannedGlassDevice(
    val name: String,
    val address: String,
    val rssi: Int,
    val ysInfo: YsManufacturerInfo? = null,
    val classicMac: String? = null,
    val device: BluetoothDevice? = null,
)

data class PacketLogEntry(
    val timestamp: String,
    val direction: String, // TX / RX / SIM
    val keyCommand: Int,
    val commandName: String,
    val index: Int,
    val flag: Int,
    val crc8: Int,
    val crcValid: Boolean,
    val packetCount: Int,
    val hex: String,
    val summary: String,
)

data class GlassUiState(
    val scanning: Boolean = false,
    val connected: Boolean = false,
    val ready: Boolean = false,
    val demoMode: Boolean = false,
    val fotaInProgress: Boolean = false,
    val deviceName: String = DirectDeviceConfig.DEVICE_MODEL_NAME,
    val mtuPayload: Int = 20,
    val batteryInfo: BatteryInfo? = null,
    val firmwareInfo: FirmwareInfo? = null,
    val mediaChanges: MediaChanges? = null,
    val mediaTrigger: MediaTriggerState? = null,
    val wifiOpenResult: WifiOpenResult? = null,
    val mediaServiceInfo: MediaServiceInfo? = null,
    val lastAiIntent: AiIntentType? = null,
    val lastNote: String = "대기 중 — 스캔 또는 시뮬레이션 모드를 시작하세요.",
)

/**
 * DZZ v1.2.0 BLE GATT Manager:
 * - Scan UUIDs 0324/0424/0425 + Manufacturer IDs 47138 (YSInfo) & 65535 (MAC 6B)
 * - Service fa00, Write ea02, Notify ea01
 * - Notify enable (properties & 16 == 16) -> MTU (mtu - 3, fallback 20) -> 200ms delay -> initDevice()
 * - WriteType: WRITE_NO_RESP(4) -> 1 else 2 (Android 33+ writeCharacteristic(char, payload, writeType))
 * - Disconnect: gatt.refresh() + gatt.close(), auto-reconnect every 5s unless FOTA
 */
@SuppressLint("MissingPermission")
class BleGlassManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val opusPipeline: OpusAudioPipeline,
) {
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private val cmdMaker = CMDMaker()
    private val acceptor = JieliBluetoothAccept(timeoutMs = 5_000L)

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var lastTargetDevice: BluetoothDevice? = null
    private var manualDisconnect = false
    private var reconnectJob: Job? = null

    private val _state = MutableStateFlow(GlassUiState())
    val state: StateFlow<GlassUiState> = _state.asStateFlow()

    private val _scannedDevices = MutableStateFlow<List<ScannedGlassDevice>>(emptyList())
    val scannedDevices: StateFlow<List<ScannedGlassDevice>> = _scannedDevices.asStateFlow()

    private val _packetLogs = MutableStateFlow<List<PacketLogEntry>>(emptyList())
    val packetLogs: StateFlow<List<PacketLogEntry>> = _packetLogs.asStateFlow()

    private val _incomingAiEvents = MutableSharedFlow<Pair<AiIntentType?, IntentImageData?>>(extraBufferCapacity = 8)
    val incomingAiEvents: SharedFlow<Pair<AiIntentType?, IntentImageData?>> = _incomingAiEvents.asSharedFlow()

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.KOREA)

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord
            val ysBytes = record?.getManufacturerSpecificData(DirectDeviceConfig.MANUFACTURER_ID_YS_INFO)
            val macBytes = record?.getManufacturerSpecificData(DirectDeviceConfig.MANUFACTURER_ID_MAC_ONLY)
            val ysInfo = ysBytes?.let { DzzPayloads.parseYsInfo(DirectDeviceConfig.MANUFACTURER_ID_YS_INFO, it) }
            val classicMac = ysInfo?.btMac ?: macBytes?.let { DzzPayloads.parseMac65535(it) }
            val name = result.device.name ?: record?.deviceName ?: "Unknown Glass"

            val item = ScannedGlassDevice(
                name = name,
                address = result.device.address,
                rssi = result.rssi,
                ysInfo = ysInfo,
                classicMac = classicMac,
                device = result.device,
            )
            _scannedDevices.update { list ->
                val filtered = list.filterNot { it.address == item.address }
                (listOf(item) + filtered).sortedByDescending { it.rssi }
            }
        }
    }

    fun startScan() {
        val scanner = adapter?.bluetoothLeScanner ?: run {
            _state.update { it.copy(lastNote = "블루투스가 꺼져 있거나 BLE 스캐너를 사용할 수 없습니다.") }
            return
        }
        val filters = DirectDeviceConfig.SCAN_SERVICE_UUIDS.map { uuid ->
            ScanFilter.Builder().setServiceUuid(ParcelUuid(uuid)).build()
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        _scannedDevices.value = emptyList()
        _state.update { it.copy(scanning = true, lastNote = "0324/0424/0425 · YSInfo(47138) 스캔 중...") }
        runCatching {
            // Use open scan as fallback if device advertises only manufacturer data without service UUID filter
            scanner.startScan(null, settings, scanCallback)
        }.onFailure {
            scanner.startScan(filters, settings, scanCallback)
        }
    }

    fun stopScan() {
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
        _state.update { it.copy(scanning = false) }
    }

    fun connect(device: BluetoothDevice, bondClassic: Boolean = false) {
        stopScan()
        manualDisconnect = false
        reconnectJob?.cancel()
        lastTargetDevice = device
        acceptor.reset()

        if (bondClassic && device.bondState == BluetoothDevice.BOND_NONE) {
            runCatching { device.createBond() }
        }

        _state.update {
            it.copy(
                demoMode = false,
                deviceName = device.name ?: device.address,
                lastNote = "GATT 연결 시도 중 (${device.address})...",
            )
        }
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    fun disconnect() {
        manualDisconnect = true
        reconnectJob?.cancel()
        cleanupGatt()
        acceptor.reset()
        opusPipeline.reset()
        _state.update {
            it.copy(connected = false, ready = false, demoMode = false, lastNote = "연결을 해제했습니다.")
        }
    }

    private fun cleanupGatt() {
        val current = gatt ?: return
        gatt = null
        writeChar = null
        notifyChar = null
        // DZZ Spec: call hidden gatt.refresh() then gatt.close()
        runCatching {
            val refresh = current.javaClass.getMethod("refresh")
            refresh.invoke(current)
        }
        runCatching { current.disconnect() }
        runCatching { current.close() }
    }

    private fun scheduleReconnectIfNeeded() {
        if (manualDisconnect || _state.value.fotaInProgress) return
        val target = lastTargetDevice ?: return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            _state.update { it.copy(lastNote = "연결 끊김 — 5초 후 자동 재연결...") }
            delay(5_000L)
            if (!manualDisconnect && !_state.value.fotaInProgress && !_state.value.connected) {
                connect(target)
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                _state.update { it.copy(connected = true, lastNote = "GATT 연결됨 — fa00 서비스 탐색 중...") }
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                cleanupGatt()
                acceptor.reset()
                _state.update { it.copy(connected = false, ready = false) }
                scheduleReconnectIfNeeded()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val service = g.getService(DirectDeviceConfig.SERVICE_UUID) ?: return
            writeChar = service.getCharacteristic(DirectDeviceConfig.WRITE_CHAR_UUID)
            notifyChar = service.getCharacteristic(DirectDeviceConfig.NOTIFY_CHAR_UUID)

            val nc = notifyChar
            // DZZ Spec: enable Notify if (properties & 16 == 16), then negotiate MTU
            if (nc != null && (nc.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) == BluetoothGattCharacteristic.PROPERTY_NOTIFY) {
                g.setCharacteristicNotification(nc, true)
                val cccd = nc.getDescriptor(DirectDeviceConfig.CCCD_UUID)
                if (cccd != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        g.writeDescriptor(cccd)
                    }
                    return
                }
            }
            requestPreferredMtu(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            requestPreferredMtu(g)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            val payload = if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) mtu - 3 else 20
            _state.update { it.copy(mtuPayload = payload) }
            onServiceBecomeReady()
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            handleIncomingBytes(value, "RX")
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            handleIncomingBytes(value, "RX")
        }
    }

    private fun requestPreferredMtu(g: BluetoothGatt) {
        val requested = runCatching { g.requestMtu(247) }.getOrDefault(false)
        if (!requested) {
            _state.update { it.copy(mtuPayload = 20) }
            onServiceBecomeReady()
        }
    }

    private fun onServiceBecomeReady() {
        scope.launch {
            delay(200L) // DZZ Spec: 200ms delay after Notify/MTU before initDevice()
            initDevice()
        }
    }

    /**
     * DZZ v1.2.0 10-step initDevice() sequence.
     */
    suspend fun initDevice() {
        val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "ANDROID_GLASS"
        sendCommand(KeyCommand.SET_SYSTEM, DzzPayloads.encodeSetSystem(androidId.take(24), "ko", 1), "1) SetSystem")
        delay(60)
        sendCommand(KeyCommand.SET_TIME_ZONE, DzzPayloads.encodeSetTimeZone(), "2) SetTimeZone")
        delay(60)
        sendCommand(KeyCommand.GET_BATTERY_INFO, ByteArray(0), "3) GetBatteryInfo")
        delay(60)
        sendCommand(KeyCommand.GET_FIRMWARE_INFO, ByteArray(0), "4) GetFirmwareInfo -> Ready")
        delay(60)
        sendCommand(KeyCommand.MEDIA_CHANGES, ByteArray(0), "5) MediaChanges")
        delay(60)
        sendCommand(KeyCommand.GET_VIDEO_CONFIG, ByteArray(0), "6) GetVideoConfig")
        delay(60)
        sendCommand(KeyCommand.GET_AUDIO_CONFIG, ByteArray(0), "7) GetAudioConfig")
        delay(60)
        sendCommand(KeyCommand.GET_MEDIA_TRIGGER, ByteArray(0), "8) GetMediaTrigger")
        delay(60)
        sendCommand(KeyCommand.GET_LOW_BATTERY_LIMIT, ByteArray(0), "9) GetLowBatteryLimit")
        delay(60)
        sendCommand(KeyCommand.GET_MIC_TYPE, ByteArray(0), "10) GetMicType")
    }

    suspend fun sendCommand(
        keyCommand: Int,
        payload: ByteArray = ByteArray(0),
        summaryOverride: String? = null,
    ): Boolean {
        val packets = cmdMaker.makePackets(keyCommand, payload)
        val first = packets.first()
        val isSim = _state.value.demoMode && gatt == null

        if (!isSim) {
            val g = gatt ?: return false
            val wc = writeChar ?: return false
            // DZZ Spec: WRITE_NO_RESP (4) -> 1 (WRITE_TYPE_NO_RESPONSE) else 2 (WRITE_TYPE_DEFAULT)
            val writeType =
                if ((wc.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }

            for (pkt in packets) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeCharacteristic(wc, pkt.bytes, writeType)
                } else {
                    @Suppress("DEPRECATION")
                    wc.writeType = writeType
                    @Suppress("DEPRECATION")
                    wc.value = pkt.bytes
                    @Suppress("DEPRECATION")
                    g.writeCharacteristic(wc)
                }
                if (packets.size > 1) delay(30)
            }
        }

        appendLog(
            direction = if (isSim) "SIM" else "TX",
            keyCommand = keyCommand,
            index = first.index,
            flag = first.flag,
            crc8 = first.crc8,
            crcValid = true,
            packetCount = packets.size,
            hex = first.bytes.toHexString(),
            summary = summaryOverride ?: "${KeyCommand.nameOf(keyCommand)} (${payload.size}B, ${packets.size} pkt)",
        )
        return true
    }

    private fun handleIncomingBytes(bytes: ByteArray, direction: String) {
        val acceptedList = acceptor.feed(bytes)
        for (pkt in acceptedList) {
            var summary = "${KeyCommand.nameOf(pkt.keyCommand)} (${pkt.payload.size}B)"
            when (pkt.keyCommand) {
                KeyCommand.GET_BATTERY_INFO -> DzzPayloads.decodeBatteryInfo(pkt.payload)?.let { info ->
                    _state.update { it.copy(batteryInfo = info) }
                    summary = "Battery ${info.level}% (state=${info.state})"
                }
                KeyCommand.GET_FIRMWARE_INFO -> DzzPayloads.decodeFirmwareInfo(pkt.payload)?.let { fw ->
                    _state.update {
                        it.copy(firmwareInfo = fw, ready = true, lastNote = "Ready — FW ${fw.version}")
                    }
                    summary = "FW ${fw.version} (platform=${fw.platform}, func=${fw.functionData.size}B) -> READY"
                }
                KeyCommand.MEDIA_CHANGES -> DzzPayloads.decodeMediaChanges(pkt.payload)?.let { mc ->
                    _state.update { it.copy(mediaChanges = mc) }
                    summary = "Photos=${mc.photos}, Videos=${mc.videos}, Records=${mc.records}"
                }
                KeyCommand.GET_MEDIA_TRIGGER -> DzzPayloads.decodeMediaTrigger(pkt.payload)?.let { mt ->
                    _state.update { it.copy(mediaTrigger = mt) }
                    summary = "Trigger ${mt.taskType} / ${mt.taskStatus}"
                }
                KeyCommand.ALLWINNER_WIFI_OPEN_RESULT -> DzzPayloads.decodeWifiOpenResult(pkt.payload)?.let { res ->
                    _state.update { it.copy(wifiOpenResult = res) }
                    summary = "WifiOpen ok=${res.isSuccess}, fn=${res.function}, mode=${res.mode}"
                }
                KeyCommand.ALLWINNER_MEDIA_SERVICE_INFO -> DzzPayloads.decodeMediaServiceInfo(pkt.payload)?.let { svc ->
                    _state.update { it.copy(mediaServiceInfo = svc, lastNote = "미디어 서버: ${svc.mediaConfigUrl}") }
                    summary = "MediaService: ${svc.mediaConfigUrl}"
                }
                KeyCommand.REQUEST_AI -> {
                    scope.launch {
                        sendCommand(KeyCommand.REQUEST_AI, DzzPayloads.encodeRequestAi(RequestAiResp.Allow, 1), "RequestAI -> Allow")
                    }
                }
                KeyCommand.AI_INTENT -> {
                    val intent = AiIntentType.from(pkt.payload.firstOrNull()?.toInt()?.and(0xFF) ?: 0)
                    _state.update { it.copy(lastAiIntent = intent, lastNote = "AI Intent: $intent") }
                    _incomingAiEvents.tryEmit(intent to null)
                    summary = "AIIntent: $intent"
                }
                KeyCommand.INTENT_IMAGE_DATA -> DzzPayloads.decodeIntentImageData(pkt.payload)?.let { img ->
                    _incomingAiEvents.tryEmit(_state.value.lastAiIntent to img)
                    summary = "IntentImage ${img.width}x${img.height} (${img.imageSize}B, ${pkt.packetCount}pkts)"
                }
                KeyCommand.RECORD_CONTROL -> {
                    val ctrl = RecordControlState.from(pkt.payload.firstOrNull()?.toInt()?.and(0xFF) ?: 2)
                    opusPipeline.onRecordControl(ctrl)
                    summary = "RecordControl($ctrl) -> Opus ${opusPipeline.state.value}"
                }
                KeyCommand.RECORD_DATA -> DzzPayloads.decodeRecordData(pkt.payload)?.let { frame ->
                    opusPipeline.onRecordData(frame)
                    summary = "Opus Frame #${frame.index} (${frame.length}B)"
                }
                KeyCommand.STOP_RECORD, KeyCommand.CLOSE_AI_CONVERSATION -> {
                    opusPipeline.onRecordControl(RecordControlState.Stop)
                    summary = "${KeyCommand.nameOf(pkt.keyCommand)} -> Opus Stop"
                }
            }

            appendLog(
                direction = direction,
                keyCommand = pkt.keyCommand,
                index = pkt.index,
                flag = pkt.flag,
                crc8 = pkt.crc8,
                crcValid = pkt.crcValid,
                packetCount = pkt.packetCount,
                hex = pkt.rawHeaderHex,
                summary = summary,
            )
        }
    }

    // --- Built-in Simulation (Demo) Mode for hardware-free verification ---
    fun setDemoMode(enabled: Boolean) {
        if (enabled) {
            _state.update {
                it.copy(
                    demoMode = true,
                    connected = true,
                    deviceName = "${DirectDeviceConfig.DEVICE_MODEL_NAME} [데모]",
                    lastNote = "시뮬레이션 모드 활성 — 0xED 루프백 실행",
                )
            }
            scope.launch { simulateInitHandshake() }
        } else {
            _state.update {
                it.copy(
                    demoMode = false,
                    connected = gatt != null,
                    ready = if (gatt == null) false else it.ready,
                    lastNote = "시뮬레이션 모드를 종료했습니다.",
                )
            }
        }
    }

    suspend fun simulateInitHandshake() {
        initDevice()
        val simMaker = CMDMaker()
        fun rx(cmd: Int, payload: ByteArray) {
            simMaker.makePackets(cmd, payload).forEach { handleIncomingBytes(it.bytes, "SIM") }
        }
        rx(KeyCommand.GET_BATTERY_INFO, byteArrayOf(88, 0))
        val ver = DirectDeviceConfig.FIRMWARE_VERSION_HINT.toByteArray()
        val fw = ByteArray(1 + ver.size + 1 + 2 + 2)
        fw[0] = ver.size.toByte()
        System.arraycopy(ver, 0, fw, 1, ver.size)
        fw[1 + ver.size] = 2
        fw[2 + ver.size] = 0
        fw[3 + ver.size] = 4 // (4+1)/2 = 2B functionData
        fw[4 + ver.size] = 0xFF.toByte()
        fw[5 + ver.size] = 0x3F.toByte()
        rx(KeyCommand.GET_FIRMWARE_INFO, fw)
        rx(KeyCommand.MEDIA_CHANGES, byteArrayOf(0, 4, 0, 1, 0, 2))
        rx(KeyCommand.GET_MEDIA_TRIGGER, byteArrayOf(0, 0))
    }

    fun simulateVisualQaMultiPacket() {
        val simMaker = CMDMaker()
        fun rx(cmd: Int, payload: ByteArray) {
            simMaker.makePackets(cmd, payload).forEach { handleIncomingBytes(it.bytes, "SIM") }
        }
        rx(KeyCommand.AI_INTENT, byteArrayOf(AiIntentType.VisualQA.value.toByte()))
        // >192B payload exercises 0xC0 -> 0x40 fragmentation + packPool reassembly
        val fakeJpeg = ByteArray(260) { i -> (i and 0xFF).toByte() }
        val payload = ByteArray(10 + fakeJpeg.size)
        payload[0] = 0
        payload[1] = 0
        payload[2] = 0x02; payload[3] = 0x80.toByte() // 640
        payload[4] = 0x01; payload[5] = 0xE0.toByte() // 480
        payload[6] = 0; payload[7] = 0; payload[8] = 0x01; payload[9] = 0x04 // 260
        System.arraycopy(fakeJpeg, 0, payload, 10, fakeJpeg.size)
        rx(KeyCommand.INTENT_IMAGE_DATA, payload)
    }

    fun clearLogs() {
        _packetLogs.value = emptyList()
    }

    private fun appendLog(
        direction: String,
        keyCommand: Int,
        index: Int,
        flag: Int,
        crc8: Int,
        crcValid: Boolean,
        packetCount: Int,
        hex: String,
        summary: String,
    ) {
        val entry = PacketLogEntry(
            timestamp = timeFmt.format(Date()),
            direction = direction,
            keyCommand = keyCommand,
            commandName = KeyCommand.nameOf(keyCommand),
            index = index,
            flag = flag,
            crc8 = crc8,
            crcValid = crcValid,
            packetCount = packetCount,
            hex = hex,
            summary = summary,
        )
        _packetLogs.update { (listOf(entry) + it).take(120) }
    }
}
