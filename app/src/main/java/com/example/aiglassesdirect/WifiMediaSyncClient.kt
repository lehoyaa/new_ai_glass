package com.example.aiglassesdirect

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class SyncedMediaFile(
    val fileName: String,
    val localFile: File,
    val bytes: Long,
)

/**
 * Allwinner Local SoftAP Media Sync Client:
 * 1) Sends AllwinnerEnterWifiMode(5121) over BLE
 * 2) Binds local SoftAP Network (without killing cellular Gemini traffic)
 * 3) Fetches media.config from AllwinnerMediaServiceInfo(5124) URL
 * 4) Downloads files safely to app filesDir/glasses_media & sends AllwinnerResourceDownloaded(5132)
 * 5) Supports AllwinnerClearAlbumResources(5131) & AllwinnerExitWifiMode(5122)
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

    suspend fun requestEnterWifiMode(
        ssid: String = DirectDeviceConfig.DEFAULT_WIFI_SSID,
        password: String = DirectDeviceConfig.DEFAULT_WIFI_PASSWORD,
        channel: Int = 6,
    ): Boolean {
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

    suspend fun bindSoftAp(ssid: String, password: String): Network? = suspendCancellableCoroutine { cont ->
        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(ssid)
            .apply { if (password.length >= 8) setWpa2Passphrase(password) }
            .build()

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
        activeCallback = cb
        connectivityManager.requestNetwork(request, cb)
    }

    fun unbindSoftAp() {
        activeCallback?.let { runCatching { connectivityManager.unregisterNetworkCallback(it) } }
        activeCallback = null
        boundNetwork = null
    }

    suspend fun syncMediaList(serviceInfo: MediaServiceInfo?): List<SyncedMediaFile> = withContext(Dispatchers.IO) {
        val host = serviceInfo?.host ?: DirectDeviceConfig.DEFAULT_GATEWAY_IP
        val port = serviceInfo?.port ?: DirectDeviceConfig.DEFAULT_HTTP_PORT
        val manifestUrl = serviceInfo?.mediaConfigUrl
            ?: "http://$host" + (if (port == 80) "" else ":$port") + "/files/media.config"
        val basePrefix = manifestUrl.substringBeforeLast("/")

        val clientBuilder = OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
        boundNetwork?.let { clientBuilder.socketFactory(it.socketFactory) }
        val http = clientBuilder.build()

        val manifestResp = http.newCall(Request.Builder().url(manifestUrl).build()).execute()
        if (!manifestResp.isSuccessful) return@withContext emptyList()
        val body = manifestResp.body?.string().orEmpty()
        val fileNames = body.lines()
            .map { it.trim().trim('"', '\'') }
            .filter { it.matches(Regex(".*\\.(jpg|jpeg|png|mp4|mov|opus|wav|mp3)$", RegexOption.IGNORE_CASE)) }
            .distinct()

        val downloaded = mutableListOf<SyncedMediaFile>()
        for (name in fileNames) {
            val fileUrl = if (name.startsWith("http", true)) name else "$basePrefix/$name"
            val cleanName = name.substringAfterLast("/")
            val target = File(mediaDir, cleanName)
            val res = http.newCall(Request.Builder().url(fileUrl).build()).execute()
            if (res.isSuccessful) {
                val bytes = res.body?.bytes() ?: continue
                target.writeBytes(bytes)
                downloaded.add(SyncedMediaFile(cleanName, target, bytes.size.toLong()))
                bleManager.sendCommand(
                    KeyCommand.ALLWINNER_RESOURCE_DOWNLOADED,
                    DzzPayloads.encodeResourceDownloaded(cleanName),
                    "ResourceDownloaded: $cleanName",
                )
            }
        }
        downloaded
    }
}
