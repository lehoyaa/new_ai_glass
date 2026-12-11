package com.example.aiglassesdirect

import java.util.UUID

/**
 * DZZ v1.2.0 Jieli / Allwinner Smart Glasses Configuration (Auto-synced from Web Studio)
 */
object DirectDeviceConfig {
    const val DEVICE_MODEL_NAME = "AIMB-G10_1493"
    const val DEVICE_MAC_ADDRESS = "C3:26:10:31:14:93"
    const val FIRMWARE_VERSION_HINT = "1.02.12_2026111004"
    const val BLUETOOTH_DEVICE_NAME = "AIMB-G10_1493"

    // DZZ v1.2.0 Verified BLE GATT UUIDs
    val SERVICE_UUID: UUID = UUID.fromString("0000fa00-0000-1000-8000-00805f9b34fb")
    val WRITE_CHAR_UUID: UUID = UUID.fromString("0000ea02-0000-1000-8000-00805f9b34fb")
    val NOTIFY_CHAR_UUID: UUID = UUID.fromString("0000ea01-0000-1000-8000-00805f9b34fb")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // Advertising Scan Service UUIDs (0324, 0424, 0425) & Manufacturer IDs (47138, 65535)
    val SCAN_SERVICE_UUIDS: List<UUID> = listOf(
        UUID.fromString("00000324-0000-1000-8000-00805f9b34fb"),
        UUID.fromString("00000424-0000-1000-8000-00805f9b34fb"),
        UUID.fromString("00000425-0000-1000-8000-00805f9b34fb"),
    )
    const val MANUFACTURER_ID_YS_INFO = 47138
    const val MANUFACTURER_ID_MAC_ONLY = 65535

    // Default Allwinner SoftAP Media Sync Parameters
    const val DEFAULT_WIFI_SSID = "M88_TXW826_AP"
    const val DEFAULT_WIFI_PASSWORD = "12345678"
    const val DEFAULT_GATEWAY_IP = "192.168.169.1"
    const val DEFAULT_HTTP_PORT = 80
    const val DEFAULT_MEDIA_MANIFEST = "media.config"

    // Gemini AI Configuration (API key entered at runtime & saved via EncryptedSharedPreferences)
    const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
    const val WAKE_WORDS_CSV = "하이 호, 하이 찬, Hey Glasses, Hey Cyan"

    // Hosted Hoyas Direct AI Glasses Web Workbench URL (auto-synced from active app origin)
    const val DEFAULT_WEB_APP_URL = "https://ais-pre-pksi3hsikjvw6qx5k5srr6-69735596577.asia-southeast1.run.app"
}
