package com.example.aiglassesdirect

import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Environment
import android.os.PatternMatcher
import android.provider.MediaStore
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class SyncedMediaFile(
    val fileName: String,
    val localFile: File,
    val bytes: Long,
)

data class SyncedWebMediaItem(
    val filename: String,
    val kind: String,
    val mimeType: String,
    val dataUrl: String,
    val host: String,
)

data class WifiWebSyncSummary(
    val ok: Boolean,
    val host: String,
    val totalFound: Int,
    val importedCount: Int,
    val message: String,
)

/**
 * Allwinner / TXW826 Local SoftAP Media Sync Client:
 * 1) Binds OkHttp directly to the active TRANSPORT_WIFI Network (so Android 10-15 doesn't route 192.168.x.x over 5G!)
 * 2) Auto-detects the connected Wi-Fi router/glasses DHCP gateway IP (192.168.169.1, 192.168.43.1, 192.168.1.1, etc.)
 * 3) Wakes glasses SoftAP over BLE (DZZ 0xED 5121 + Oudmon/QCSDK fallback) & binds SoftAP via WifiNetworkSpecifier
 * 4) Saves every synced photo/video to BOTH app filesDir/glasses_media AND phone Gallery (Pictures/HoyasGlasses)
 */
class WifiMediaSyncClient(
    private val context: Context,
    private val bleManager: BleGlassManager,
) {
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private var activeCallback: ConnectivityManager.NetworkCallback? = null
    private var boundNetwork: Network? = null

    val mediaDir: File
        get() = File(context.filesDir, "glasses_media").apply { mkdirs() }

    @Suppress("DEPRECATION")
    private fun findActiveWifiNetwork(): Network? {
        return runCatching {
            val all = connectivityManager.allNetworks
            all.firstOrNull { net ->
                val caps = connectivityManager.getNetworkCapabilities(net)
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        }.getOrNull()
    }

    private fun detectWifiGatewayIp(network: Network?): String? {
        val target = network ?: return null
        return runCatching {
            val lp = connectivityManager.getLinkProperties(target) ?: return@runCatching null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val dhcp = lp.dhcpServerAddress
                if (dhcp is Inet4Address) {
                    val hostAddr = dhcp.hostAddress
                    if (!hostAddr.isNullOrBlank() && hostAddr != "0.0.0.0") return@runCatching hostAddr
                }
            }
            lp.routes.firstNotNullOfOrNull { route ->
                val gw = route.gateway
                if (gw is Inet4Address) {
                    val addr = gw.hostAddress
                    if (!addr.isNullOrBlank() && addr != "0.0.0.0") addr else null
                } else null
            }
        }.getOrNull()
    }

    private fun saveToGalleryMediaStore(fileName: String, mimeType: String, kind: String, bytes: ByteArray) {
        runCatching {
            val resolver = context.contentResolver
            val (collection, relPath) = when (kind) {
                "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_MOVIES}/HoyasGlasses"
                "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_MUSIC}/HoyasGlasses"
                else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_PICTURES}/HoyasGlasses"
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values) ?: return
            resolver.openOutputStream(uri)?.use { out ->
                out.write(bytes)
                out.flush()
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
    }

    suspend fun requestEnterWifiMode(
        ssid: String = DirectDeviceConfig.DEFAULT_WIFI_SSID,
        password: String = DirectDeviceConfig.DEFAULT_WIFI_PASSWORD,
        channel: Int = 6,
    ): Boolean {
        val proto = bleManager.state.value.protocol
        if (proto == "oudmon_large" || proto == "qcsdk_uart" || proto == "jieli_rcsp") {
            // Send Oudmon/QCSDK Wi-Fi file-sync enable packet (0x02 0x01 0x04 & 0xBC 0x41 0x01)
            bleManager.sendRawBytes(byteArrayOf(0x02, 0x01, 0x04), "Legacy EnterWifiMode(02 01 04)")
            delay(250L)
            return bleManager.sendRawBytes(
                byteArrayOf(0xBC.toByte(), 0x41, 0x01, 0x00, 0x01),
                "Legacy EnterWifiMode(BC 41 01)",
            )
        }
        val payload = DzzPayloads.encodeEnterWifiMode(
            function = AllwinnerWifiFunction.FileSync,
            mode = AllwinnerWifiMode.AP,
            channel = channel,
            ssid = ssid,
            password = password,
        )
        return bleManager.sendCommand(KeyCommand.ALLWINNER_ENTER_WIFI_MODE, payload, "EnterWifiMode AP=$ssid")
    }

    suspend fun requestExitWifiMode(): Boolean {
        unbindSoftAp()
        return bleManager.sendCommand(KeyCommand.ALLWINNER_EXIT_WIFI_MODE, ByteArray(0), "ExitWifiMode")
    }

    suspend fun clearGlassesAlbumResources(): Boolean =
        bleManager.sendCommand(KeyCommand.ALLWINNER_CLEAR_ALBUM_RESOURCES, ByteArray(0), "ClearAlbumResources")

    private suspend fun requestWifiSpecifier(specifier: WifiNetworkSpecifier, timeoutMs: Long): Network? =
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(specifier)
                    .build()

                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        boundNetwork = network
                        if (cont.isActive) cont.resume(network)
                    }

                    override fun onUnavailable() {
                        if (cont.isActive) cont.resume(null)
                    }
                }
                unbindSoftAp()
                activeCallback = cb
                runCatching { connectivityManager.requestNetwork(request, cb) }
                    .onFailure { if (cont.isActive) cont.resume(null) }
            }
        }

    suspend fun bindSoftAp(ssid: String, password: String, timeoutMs: Long = 12_000L): Network? {
        val cleanSsid = ssid.trim()
        // 1) Try exact configured SSID first
        if (cleanSsid.isNotEmpty()) {
            val exactSpec = WifiNetworkSpecifier.Builder()
                .setSsid(cleanSsid)
                .apply { if (password.length >= 8) setWpa2Passphrase(password) }
                .build()
            val net = requestWifiSpecifier(exactSpec, timeoutMs = timeoutMs.coerceAtMost(8_000L))
            if (net != null) return net
        }
        // 2) Fallback prefix match (e.g. "AIMB" matches AIMB_G10_AP, AIMB-G10_1493, AIMB_G10_1493)
        val prefix = cleanSsid.substringBefore("_").substringBefore("-").ifBlank { "AIMB" }
        val patternSpec = WifiNetworkSpecifier.Builder()
            .setSsidPattern(PatternMatcher(prefix, PatternMatcher.PATTERN_PREFIX))
            .apply { if (password.length >= 8) setWpa2Passphrase(password) }
            .build()
        return requestWifiSpecifier(patternSpec, timeoutMs = timeoutMs)
    }

    fun unbindSoftAp() {
        activeCallback?.let { runCatching { connectivityManager.unregisterNetworkCallback(it) } }
        activeCallback = null
        boundNetwork = null
    }

    private fun parseManifestNames(rawBody: String): List<String> {
        val names = LinkedHashSet<String>()
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return emptyList()

        if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
            runCatching {
                val arr: JSONArray? = if (trimmed.startsWith("[")) {
                    JSONArray(trimmed)
                } else {
                    val obj = JSONObject(trimmed)
                    obj.optJSONArray("files") ?: obj.optJSONArray("items")
                }
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val el = arr.opt(i)
                        if (el is String && el.isNotBlank()) names.add(el.trim())
                        else if (el is JSONObject) {
                            val cand = el.optString("name")
                                .ifBlank { el.optString("filename") }
                                .ifBlank { el.optString("path") }
                                .ifBlank { el.optString("url") }
                                .trim()
                            if (cand.isNotBlank()) names.add(cand)
                        }
                    }
                }
            }
        }

        if (trimmed.contains("href=", ignoreCase = true)) {
            val hrefRegex = Regex("href=[\"']([^\"']+\\.(?:jpg|jpeg|png|mp4|mov|avi|opus|wav|mp3|aac))[\"']", RegexOption.IGNORE_CASE)
            hrefRegex.findAll(trimmed).forEach { m ->
                val v = m.groupValues.getOrNull(1)?.trim().orEmpty()
                if (v.isNotBlank()) names.add(v)
            }
        }

        if (names.isEmpty()) {
            val extRegex = Regex(".*\\.(jpg|jpeg|png|mp4|mov|avi|opus|wav|mp3|aac)$", RegexOption.IGNORE_CASE)
            trimmed.lines().forEach { line ->
                val clean = line.trim().trim('"', '\'').split(Regex("[\\s,;]+")).firstOrNull().orEmpty()
                if (extRegex.matches(clean)) names.add(clean)
            }
        }
        return names.toList()
    }

    private fun buildHttpClient(explicitNetwork: Network? = null): OkHttpClient {
        val b = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
        val wifiNet = explicitNetwork ?: boundNetwork ?: findActiveWifiNetwork()
        wifiNet?.let { b.socketFactory(it.socketFactory) }
        return b.build()
    }

    suspend fun syncMediaList(serviceInfo: MediaServiceInfo?): List<SyncedMediaFile> = withContext(Dispatchers.IO) {
        val activeWifi = boundNetwork ?: findActiveWifiNetwork()
        val host = serviceInfo?.host ?: detectWifiGatewayIp(activeWifi) ?: DirectDeviceConfig.DEFAULT_GATEWAY_IP
        val port = serviceInfo?.port ?: DirectDeviceConfig.DEFAULT_HTTP_PORT
        val manifestUrl = serviceInfo?.mediaConfigUrl
            ?: "http://$host" + (if (port == 80) "" else ":$port") + "/files/media.config"
        val basePrefix = manifestUrl.substringBeforeLast("/")

        val http = buildHttpClient(activeWifi)
        val manifestResp = runCatching { http.newCall(Request.Builder().url(manifestUrl).build()).execute() }.getOrNull()
            ?: return@withContext emptyList()
        if (!manifestResp.isSuccessful) return@withContext emptyList()
        val body = manifestResp.body?.string().orEmpty()
        val fileNames = parseManifestNames(body)

        val downloaded = mutableListOf<SyncedMediaFile>()
        for (name in fileNames.take(20)) {
            val fileUrl = if (name.startsWith("http", true)) name else "$basePrefix/$name"
            val cleanName = name.substringAfterLast("/")
            val target = File(mediaDir, cleanName)
            val res = runCatching { http.newCall(Request.Builder().url(fileUrl).build()).execute() }.getOrNull() ?: continue
            res.use { r ->
                if (r.isSuccessful) {
                    val bytes = r.body?.bytes() ?: return@use
                    target.writeBytes(bytes)
                    saveToGalleryMediaStore(cleanName, "image/jpeg", "photo", bytes)
                    downloaded.add(SyncedMediaFile(cleanName, target, bytes.size.toLong()))
                    bleManager.sendCommand(
                        KeyCommand.ALLWINNER_RESOURCE_DOWNLOADED,
                        DzzPayloads.encodeResourceDownloaded(cleanName),
                        "ResourceDownloaded: $cleanName",
                    )
                }
            }
        }
        downloaded
    }

    suspend fun syncMediaForWeb(
        hostsCsv: String = DirectDeviceConfig.DEFAULT_GATEWAY_IP,
        port: Int = DirectDeviceConfig.DEFAULT_HTTP_PORT,
        ssid: String = DirectDeviceConfig.DEFAULT_WIFI_SSID,
        password: String = DirectDeviceConfig.DEFAULT_WIFI_PASSWORD,
        autoBindWifi: Boolean = true,
        onItemReady: (SyncedWebMediaItem) -> Unit,
    ): WifiWebSyncSummary = withContext(Dispatchers.IO) {
        val svcInfo = bleManager.state.value.mediaServiceInfo
        val initialWifi = boundNetwork ?: findActiveWifiNetwork()
        val hosts = linkedSetOf<String>().apply {
            svcInfo?.host?.takeIf { it.isNotBlank() }?.let { add(it) }
            detectWifiGatewayIp(initialWifi)?.let { add(it) }
            hostsCsv.split(",").map { it.trim() }.filter { it.isNotBlank() }.forEach { add(it) }
            add(DirectDeviceConfig.DEFAULT_GATEWAY_IP)
            add("192.168.169.1")
            add("192.168.43.1")
            add("192.168.1.1")
            add("192.168.8.1")
        }
        val effectivePort = svcInfo?.port ?: if (port in 1..65535) port else 80
        val manifestPaths = listOf("/files/media.config", "/media.config", "/files/", "/DCIM/", "/DCIM/100MEDIA/")

        suspend fun tryFetchOnce(targetNet: Network?): WifiWebSyncSummary? {
            val http = buildHttpClient(targetNet)
            for (host in hosts) {
                val base = if (effectivePort == 80) "http://$host" else "http://$host:$effectivePort"
                for (mp in manifestPaths) {
                    val url = "$base$mp"
                    val resp = runCatching { http.newCall(Request.Builder().url(url).build()).execute() }.getOrNull() ?: continue
                    val body = resp.use { r ->
                        if (!r.isSuccessful) return@use null
                        r.body?.string().orEmpty()
                    } ?: continue

                    val names = parseManifestNames(body)
                    if (names.isEmpty() && !mp.contains("media.config")) continue

                    var imported = 0
                    for (rawName in names.take(20)) {
                        val lower = rawName.lowercase()
                        val kind = when {
                            lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".avi") -> "video"
                            lower.endsWith(".opus") || lower.endsWith(".wav") || lower.endsWith(".mp3") || lower.endsWith(".aac") -> "audio"
                            else -> "photo"
                        }
                        val mime = when {
                            lower.endsWith(".png") -> "image/png"
                            kind == "video" -> "video/mp4"
                            lower.endsWith(".opus") -> "audio/ogg"
                            lower.endsWith(".wav") -> "audio/wav"
                            kind == "audio" -> "audio/mpeg"
                            else -> "image/jpeg"
                        }
                        val fileUrl = when {
                            rawName.startsWith("http", true) -> rawName
                            rawName.startsWith("/") -> "$base$rawName"
                            mp.endsWith("/") -> "$base$mp$rawName"
                            else -> "$base/files/$rawName"
                        }
                        val cleanName = rawName.substringAfterLast("/")
                        val fileResp = runCatching { http.newCall(Request.Builder().url(fileUrl).build()).execute() }.getOrNull() ?: continue
                        fileResp.use { fr ->
                            if (!fr.isSuccessful) return@use
                            val bytes = fr.body?.bytes() ?: return@use
                            if (bytes.isEmpty() || bytes.size > 12 * 1024 * 1024) return@use
                            runCatching { File(mediaDir, cleanName).writeBytes(bytes) }
                            saveToGalleryMediaStore(cleanName, mime, kind, bytes)
                            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                            onItemReady(
                                SyncedWebMediaItem(
                                    filename = cleanName,
                                    kind = kind,
                                    mimeType = mime,
                                    dataUrl = "data:$mime;base64,$b64",
                                    host = host,
                                )
                            )
                            imported += 1
                            if (bleManager.state.value.connected) {
                                bleManager.sendCommand(
                                    KeyCommand.ALLWINNER_RESOURCE_DOWNLOADED,
                                    DzzPayloads.encodeResourceDownloaded(cleanName),
                                    "ResourceDownloaded: $cleanName",
                                )
                            }
                        }
                    }

                    val msg = when {
                        imported > 0 -> "네이티브 Wi-Fi($host)에서 미디어 ${imported}개를 앱 앨범과 갤러리(Pictures/HoyasGlasses)에 저장했습니다."
                        names.isNotEmpty() -> "안경 Wi-Fi($host)에서 ${names.size}개 항목을 확인했습니다."
                        else -> "안경 Wi-Fi($host) 연결 완료 — 저장된 새 미디어가 없습니다."
                    }
                    return WifiWebSyncSummary(true, host, names.size, imported, msg)
                }
            }
            return null
        }

        // 1) Fast path: try immediately over currently connected Wi-Fi (even when phone is on manual glasses Wi-Fi + 5G)
        tryFetchOnce(initialWifi)?.let { return@withContext it }

        // 2) Auto-open glasses SoftAP via BLE + bind Android WifiNetworkSpecifier
        if (autoBindWifi) {
            if (bleManager.state.value.connected) {
                requestEnterWifiMode(ssid = ssid, password = password)
                delay(2_200L)
            }
            val net = bindSoftAp(ssid = ssid, password = password, timeoutMs = 12_000L)
            if (net != null) {
                delay(900L)
                detectWifiGatewayIp(net)?.let { hosts.add(it) }
                bleManager.state.value.mediaServiceInfo?.host?.takeIf { it.isNotBlank() }?.let { hosts.add(it) }
                tryFetchOnce(net)?.let { return@withContext it }
            }
        }

        val gwHint = detectWifiGatewayIp(findActiveWifiNetwork())
        val currentWifiNote = if (gwHint != null && gwHint !in setOf("192.168.169.1", "192.168.43.1")) {
            "현재 스마트폰이 일반 공유기 Wi-Fi($gwHint)에 연결되어 있습니다. "
        } else ""

        WifiWebSyncSummary(
            ok = false,
            host = hosts.firstOrNull() ?: DirectDeviceConfig.DEFAULT_GATEWAY_IP,
            totalFound = 0,
            importedCount = 0,
            message = "${currentWifiNote}안경 Wi-Fi 서버(192.168.169.1/files/media.config)에 접속하지 못했습니다. ① BLE 연결 후 안경 Wi-Fi를 켜고 ② [스마트폰 Wi-Fi 설정 열기]에서 안경 핫스팟($ssid 등)에 연결한 뒤 다시 [안경 Wi-Fi 사진 동기화]를 눌러 주세요.",
        )
    }
}
