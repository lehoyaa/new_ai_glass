package com.example.aiglassesdirect

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(service: GeminiGlassService?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val requiredPermissions = remember {
        buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.RECORD_AUDIO)
        }.toTypedArray()
    }

    var selectedTab by remember { mutableIntStateOf(0) } // 0 = AI Workbench WebView, 1 = Native BLE DZZ
    var showBlePicker by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var autoWifiSyncTriggered by remember { mutableStateOf(false) }
    var pendingFilePathCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    val fileChooserLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = pendingFilePathCallback
        pendingFilePathCallback = null
        if (cb != null) {
            val uris = mutableListOf<Uri>()
            if (result.resultCode == Activity.RESULT_OK) {
                val data = result.data
                val clip = data?.clipData
                if (clip != null) {
                    for (i in 0 until clip.itemCount) {
                        clip.getItemAt(i)?.uri?.let { uris.add(it) }
                    }
                } else {
                    data?.data?.let { uris.add(it) }
                }
            }
            cb.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
        }
    }
    var permissionStatus by remember { mutableStateOf("Android 12+ BLE · 카메라 · 마이크 · 근처 Wi-Fi 권한을 허용해 주세요.") }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val denied = grants.filterValues { !it }.keys
        permissionStatus = if (denied.isEmpty()) "필수 권한이 모두 허용되었습니다."
        else "미허용 권한: ${denied.joinToString { it.substringAfterLast('.') }} (앱 설정에서 허용 가능)"
        service?.promoteToForegroundIfPermitted()
        // Auto-connect AI glasses immediately once permissions are handled
        service?.bleManager?.autoConnectOnLaunch()
        // Notify WebView so voice command standby starts right after mic permission is granted
        webViewRef?.post {
            webViewRef?.evaluateJavascript(
                "window.__onHoyasPermissionsGranted && window.__onHoyasPermissionsGranted();",
                null,
            )
        }
    }

    LaunchedEffect(Unit) {
        permLauncher.launch(requiredPermissions)
    }

    // Also attempt automatic BLE connection as soon as GeminiGlassService binds
    LaunchedEffect(service) {
        if (service != null) {
            delay(600L)
            service.bleManager.autoConnectOnLaunch()
        }
    }

    BackHandler(enabled = showBlePicker || selectedTab == 1 || (selectedTab == 0 && webViewRef?.canGoBack() == true)) {
        when {
            showBlePicker -> {
                showBlePicker = false
                service?.bleManager?.stopScan()
            }
            selectedTab == 1 -> selectedTab = 0
            else -> webViewRef?.goBack()
        }
    }

    val uiState by (service?.bleManager?.state ?: MutableStateFlow(GlassUiState())).collectAsStateWithLifecycle()
    val scanned by (service?.bleManager?.scannedDevices ?: MutableStateFlow(emptyList())).collectAsStateWithLifecycle()
    val logs by (service?.bleManager?.packetLogs ?: MutableStateFlow(emptyList())).collectAsStateWithLifecycle()
    val opusState by (service?.opusPipeline?.state ?: MutableStateFlow(OpusPipelineState.Idle)).collectAsStateWithLifecycle()
    val opusFrames by (service?.opusPipeline?.frameCount ?: MutableStateFlow(0)).collectAsStateWithLifecycle()
    val geminiReply by (service?.lastGeminiReply ?: MutableStateFlow("")).collectAsStateWithLifecycle()

    fun pushNativeBleStateToWeb(targetWebView: WebView?) {
        val wv = targetWebView ?: return
        val payload = JSONObject().apply {
            put("connected", uiState.connected)
            put("writable", uiState.writable)
            put("protocol", uiState.protocol)
            put("ready", uiState.ready)
            put("scanning", uiState.scanning)
            put("demoMode", uiState.demoMode)
            put("deviceName", uiState.deviceName)
            put("mtuPayload", uiState.mtuPayload)
            put("lastNote", uiState.lastNote)
            uiState.batteryInfo?.let {
                put("batteryLevel", it.level)
                put("batteryState", it.state)
            }
            uiState.firmwareInfo?.let {
                put("firmwareVersion", it.version)
            }
            uiState.mediaChanges?.let {
                put("mediaPhotos", it.photos)
                put("mediaVideos", it.videos)
                put("mediaRecords", it.records)
            }
            uiState.mediaServiceInfo?.let {
                put("mediaHost", it.host)
                put("mediaPort", it.port)
                put("mediaUrl", it.rawUrl)
            }
            logs.firstOrNull()?.let { latest ->
                put(
                    "latestLog",
                    JSONObject().apply {
                        put("timestamp", latest.timestamp)
                        put("direction", latest.direction)
                        put("keyCommand", latest.keyCommand)
                        put("commandName", latest.commandName)
                        put("index", latest.index)
                        put("flag", latest.flag)
                        put("crc8", latest.crc8)
                        put("crcValid", latest.crcValid)
                        put("packetCount", latest.packetCount)
                        put("hex", latest.hex)
                        put("summary", latest.summary)
                    },
                )
            }
        }
        wv.post {
            wv.evaluateJavascript(
                "window.__onHoyasNativeBleState && window.__onHoyasNativeBleState($payload);",
                null,
            )
        }
    }

    fun runNativeWifiSyncForWeb(
        hostsCsv: String,
        port: Int,
        ssid: String,
        password: String,
        autoBindWifi: Boolean,
    ) {
        val svc = service ?: return
        scope.launch {
            val summary = svc.wifiSyncClient.syncMediaForWeb(
                hostsCsv = hostsCsv,
                port = port,
                ssid = ssid,
                password = password,
                autoBindWifi = autoBindWifi,
            ) { item ->
                val itemJson = JSONObject().apply {
                    put("filename", item.filename)
                    put("kind", item.kind)
                    put("mimeType", item.mimeType)
                    put("dataUrl", item.dataUrl)
                    put("host", item.host)
                }
                webViewRef?.post {
                    webViewRef?.evaluateJavascript(
                        "window.__onHoyasNativeWifiSyncItem && window.__onHoyasNativeWifiSyncItem($itemJson);",
                        null,
                    )
                }
            }
            val doneJson = JSONObject().apply {
                put("ok", summary.ok)
                put("host", summary.host)
                put("totalFound", summary.totalFound)
                put("importedCount", summary.importedCount)
                put("message", summary.message)
            }
            webViewRef?.post {
                webViewRef?.evaluateJavascript(
                    "window.__onHoyasNativeWifiSyncDone && window.__onHoyasNativeWifiSyncDone($doneJson);",
                    null,
                )
            }
        }
    }

    LaunchedEffect(uiState, logs, webViewRef) {
        pushNativeBleStateToWeb(webViewRef)
    }

    // Forward BLE IntentImageData(4619) snapshots straight into WebView Album
    LaunchedEffect(service, webViewRef) {
        val svc = service ?: return@LaunchedEffect
        svc.bleManager.incomingAiEvents.collect { (_, img) ->
            if (img != null && img.data.isNotEmpty()) {
                val mime = if (img.format == 1) "image/png" else "image/jpeg"
                val b64 = Base64.encodeToString(img.data, Base64.NO_WRAP)
                val imgJson = JSONObject().apply {
                    put("dataUrl", "data:$mime;base64,$b64")
                    put("mimeType", mime)
                    put("width", img.width)
                    put("height", img.height)
                    put("imageSize", img.imageSize)
                }
                webViewRef?.post {
                    webViewRef?.evaluateJavascript(
                        "window.__onHoyasNativeBleImage && window.__onHoyasNativeBleImage($imgJson);",
                        null,
                    )
                }
            }
        }
    }

    // Forward background wake-word hits ("하이호", "하이찬", etc.) to WebView to activate voice mode on demand
    LaunchedEffect(service, webViewRef) {
        val svc = service ?: return@LaunchedEffect
        svc.wakeWordManager.wakeWordHits.collect { hit ->
            val qWake = JSONObject.quote(hit.matchedWake)
            val qText = JSONObject.quote(hit.transcript)
            webViewRef?.post {
                webViewRef?.evaluateJavascript(
                    "window.__onHoyasWakeWordDetected && window.__onHoyasWakeWordDetected($qWake, $qText);",
                    null,
                )
            }
        }
    }

    // Sync background wake-word standby status badge to WebView
    LaunchedEffect(service, webViewRef) {
        val svc = service ?: return@LaunchedEffect
        svc.wakeWordManager.standbyActive.collect { active ->
            webViewRef?.post {
                webViewRef?.evaluateJavascript(
                    "window.__onHoyasWakeStandbyState && window.__onHoyasWakeStandbyState($active);",
                    null,
                )
            }
        }
    }

    // Auto-connect Wi-Fi AP & sync photos once after BLE connects on startup
    LaunchedEffect(uiState.connected, uiState.ready, service, webViewRef) {
        if (service != null && webViewRef != null && uiState.connected && !autoWifiSyncTriggered) {
            autoWifiSyncTriggered = true
            delay(if (uiState.ready) 1_200L else 3_500L)
            runNativeWifiSyncForWeb(
                hostsCsv = DirectDeviceConfig.DEFAULT_GATEWAY_IP,
                port = DirectDeviceConfig.DEFAULT_HTTP_PORT,
                ssid = DirectDeviceConfig.DEFAULT_WIFI_SSID,
                password = DirectDeviceConfig.DEFAULT_WIFI_PASSWORD,
                autoBindWifi = true,
            )
        }
    }

    var apiKeyInput by remember(service) { mutableStateOf(service?.getGeminiApiKey().orEmpty()) }
    var voicePrompt by remember { mutableStateOf("눈앞에 보이는 내용을 한 문장으로 설명해 줘") }
    var expShutterMute by remember { mutableStateOf(false) }
    var expLedOn by remember { mutableStateOf(true) }
    var customCmd by remember { mutableStateOf("4622") }
    var customHex by remember { mutableStateOf("01 01") }

    val assetLoader = remember(context) {
        WebViewAssetLoader.Builder()
            .addPathHandler("/", WebViewAssetLoader.AssetsPathHandler(context))
            .build()
    }
    val hasBundledWebApp = remember(context) {
        runCatching { context.assets.open("index.html").use { true } }.getOrDefault(false)
    }
    val entryUrl = remember(hasBundledWebApp) {
        if (hasBundledWebApp) "https://appassets.androidplatform.net/index.html"
        else DirectDeviceConfig.DEFAULT_WEB_APP_URL
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.White)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // Keep full-screen WebView mounted so switching to Native BLE preserves web state
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.databaseEnabled = true
                    settings.allowFileAccess = true
                    settings.allowContentAccess = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    settings.setGeolocationEnabled(true)
                    // Remove "; wv" token and mark as HoyasDirectAIApk so web UI uses Native Android BLE bridge
                    settings.userAgentString =
                        settings.userAgentString.replace("; wv", "") + " HoyasDirectAIApk/1.7.3"
                    runCatching {
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    }
                    addJavascriptInterface(
                        object {
                            @JavascriptInterface
                            fun isNativeBleAvailable(): Boolean = true

                            @JavascriptInterface
                            fun openNativeBle() {
                                post { selectedTab = 1 }
                            }

                            @JavascriptInterface
                            fun autoConnectGlasses() {
                                post { service?.bleManager?.autoConnectOnLaunch() }
                            }

                            @JavascriptInterface
                            fun openBlePicker() {
                                post {
                                    permLauncher.launch(requiredPermissions)
                                    showBlePicker = true
                                    service?.bleManager?.startScan()
                                }
                            }

                            @JavascriptInterface
                            fun startBleScan() {
                                post { service?.bleManager?.startScan() }
                            }

                            @JavascriptInterface
                            fun stopBleScan() {
                                post { service?.bleManager?.stopScan() }
                            }

                            @JavascriptInterface
                            fun disconnectBle() {
                                post { service?.bleManager?.disconnect() }
                            }

                            @JavascriptInterface
                            fun sendBleCommandHex(keyCommand: Int, payloadHex: String, summary: String) {
                                post {
                                    scope.launch {
                                        service?.bleManager?.sendCommand(
                                            keyCommand,
                                            payloadHex.hexToByteArray(),
                                            summary.ifBlank { null },
                                        )
                                    }
                                }
                            }

                            @JavascriptInterface
                            fun sendRawBytesHex(hexString: String, summary: String) {
                                post {
                                    scope.launch {
                                        service?.bleManager?.sendRawBytes(
                                            hexString.hexToByteArray(),
                                            summary.ifBlank { null },
                                        )
                                    }
                                }
                            }

                            @JavascriptInterface
                            fun requestWifiSync() {
                                post {
                                    scope.launch { service?.wifiSyncClient?.requestEnterWifiMode() }
                                }
                            }

                            @JavascriptInterface
                            fun syncWifiMediaNow(
                                hostsCsv: String,
                                port: Int,
                                ssid: String,
                                password: String,
                                autoBindWifi: Boolean,
                            ) {
                                post {
                                    runNativeWifiSyncForWeb(
                                        hostsCsv = hostsCsv.ifBlank { DirectDeviceConfig.DEFAULT_GATEWAY_IP },
                                        port = if (port in 1..65535) port else DirectDeviceConfig.DEFAULT_HTTP_PORT,
                                        ssid = ssid.ifBlank { DirectDeviceConfig.DEFAULT_WIFI_SSID },
                                        password = password.ifBlank { DirectDeviceConfig.DEFAULT_WIFI_PASSWORD },
                                        autoBindWifi = autoBindWifi,
                                    )
                                }
                            }

                            @JavascriptInterface
                            fun startWakeWordStandby(wakeWordsJson: String) {
                                post { service?.wakeWordManager?.startStandby(wakeWordsJson) }
                            }

                            @JavascriptInterface
                            fun stopWakeWordStandby() {
                                post { service?.wakeWordManager?.stopStandby() }
                            }

                            @JavascriptInterface
                            fun setWakeWords(wakeWordsJson: String) {
                                post { service?.wakeWordManager?.updateWakeWordsFromJson(wakeWordsJson) }
                            }

                            @JavascriptInterface
                            fun isWakeWordStandbyActive(): Boolean =
                                service?.wakeWordManager?.standbyActive?.value ?: false

                            @JavascriptInterface
                            fun openWifiSettings() {
                                post {
                                    runCatching {
                                        val intent = Intent(Settings.Panel.ACTION_WIFI).apply {
                                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                        context.startActivity(intent)
                                    }.onFailure {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            )
                                        }
                                    }
                                }
                            }

                            @JavascriptInterface
                            fun openGalleryFolder() {
                                post {
                                    runCatching {
                                        val intent = Intent(Intent.ACTION_VIEW).apply {
                                            setDataAndType(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*")
                                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                        context.startActivity(intent)
                                    }.onFailure {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Intent.ACTION_GET_CONTENT).apply {
                                                    type = "image/*"
                                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                }
                                            )
                                        }
                                    }
                                }
                            }

                            @JavascriptInterface
                            fun speakTts(text: String) {
                                post { service?.speakTts(text) }
                            }

                            @JavascriptInterface
                            fun getSavedGeminiApiKey(): String = service?.getGeminiApiKey().orEmpty()

                            @JavascriptInterface
                            fun saveGeminiApiKey(key: String) {
                                post { service?.saveGeminiApiKey(key) }
                            }

                            @JavascriptInterface
                            fun reloadWeb() {
                                post { loadUrl(entryUrl) }
                            }

                            @JavascriptInterface
                            fun getAppVersion(): String = "1.7.3"
                        },
                        "HoyasNativeAndroid",
                    )
                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: WebResourceRequest,
                        ): WebResourceResponse? {
                            val reqUrl = request.url
                            if (hasBundledWebApp && reqUrl.host == "appassets.androidplatform.net") {
                                val reqPath = reqUrl.path.orEmpty()
                                if (!reqPath.startsWith("/api/")) {
                                    val direct = assetLoader.shouldInterceptRequest(reqUrl)
                                    if (direct != null && direct.data != null) {
                                        return direct
                                    }
                                    if (!reqPath.contains(".")) {
                                        return assetLoader.shouldInterceptRequest(
                                            Uri.parse("https://appassets.androidplatform.net/index.html")
                                        )
                                    }
                                }
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            pushNativeBleStateToWeb(view)
                        }

                        override fun onReceivedHttpError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            errorResponse: WebResourceResponse?,
                        ) {
                            super.onReceivedHttpError(view, request, errorResponse)
                            if (request?.isForMainFrame == true && (errorResponse?.statusCode ?: 0) >= 400 && !hasBundledWebApp) {
                                selectedTab = 1
                            }
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?,
                        ) {
                            super.onReceivedError(view, request, error)
                            if (request?.isForMainFrame == true && !hasBundledWebApp) {
                                selectedTab = 1
                            }
                        }
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onPermissionRequest(request: PermissionRequest) {
                            runCatching { request.grant(request.resources) }
                        }

                        override fun onGeolocationPermissionsShowPrompt(
                            origin: String,
                            callback: GeolocationPermissions.Callback,
                        ) {
                            callback.invoke(origin, true, false)
                        }

                        override fun onShowFileChooser(
                            webView: WebView?,
                            filePathCallback: ValueCallback<Array<Uri>>?,
                            fileChooserParams: FileChooserParams?,
                        ): Boolean {
                            pendingFilePathCallback?.onReceiveValue(null)
                            pendingFilePathCallback = filePathCallback
                            val acceptTypes = fileChooserParams?.acceptTypes
                                ?.map { it.trim() }
                                ?.filter { it.isNotEmpty() }
                                .orEmpty()
                            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                                type = if (acceptTypes.size == 1 && acceptTypes.first().contains("/")) {
                                    acceptTypes.first()
                                } else {
                                    "*/*"
                                }
                                if (acceptTypes.size > 1) {
                                    putExtra(Intent.EXTRA_MIME_TYPES, acceptTypes.toTypedArray())
                                }
                            }
                            return runCatching {
                                fileChooserLauncher.launch(intent)
                                true
                            }.getOrElse {
                                pendingFilePathCallback?.onReceiveValue(null)
                                pendingFilePathCallback = null
                                false
                            }
                        }
                    }
                    loadUrl(entryUrl)
                    webViewRef = this
                }
            },
        )

        if (showBlePicker) {
            AlertDialog(
                onDismissRequest = {
                    showBlePicker = false
                    service?.bleManager?.stopScan()
                },
                title = {
                    Text(
                        "네이티브 Android BLE 안경 연결",
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            if (uiState.connected) "현재 연결됨: ${uiState.deviceName} (${uiState.lastNote})"
                            else if (uiState.scanning) "주변 BLE 스마트 안경 스캔 중... (${scanned.size}개 발견)"
                            else uiState.lastNote,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (scanned.isEmpty()) {
                            Text(
                                "안경 전원을 켜고 블루투스·위치 권한을 허용한 뒤 잠시 기다려 주세요.",
                                fontSize = 12.sp,
                            )
                        } else {
                            LazyColumn(
                                modifier = Modifier.heightIn(max = 260.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                items(scanned.take(12)) { dev ->
                                    OutlinedButton(
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = {
                                            dev.device?.let { target ->
                                                service?.bleManager?.connect(target)
                                                showBlePicker = false
                                            }
                                        },
                                    ) {
                                        Column(Modifier.fillMaxWidth()) {
                                            Text(
                                                dev.name,
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 13.sp,
                                            )
                                            Text(
                                                "${dev.address} · ${dev.rssi}dBm" + (dev.classicMac?.let { " · BT $it" } ?: ""),
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 11.sp,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            if (uiState.scanning) service?.bleManager?.stopScan()
                            else service?.bleManager?.startScan()
                        },
                    ) {
                        Text(if (uiState.scanning) "스캔 중지" else "다시 스캔")
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(
                            onClick = {
                                showBlePicker = false
                                service?.bleManager?.stopScan()
                                selectedTab = 1
                            },
                        ) {
                            Text("BLE 상세")
                        }
                        TextButton(
                            onClick = {
                                showBlePicker = false
                                service?.bleManager?.stopScan()
                            },
                        ) {
                            Text("닫기")
                        }
                    }
                },
            )
        }

        if (selectedTab == 1) {
            Scaffold(
                modifier = Modifier.fillMaxSize(),
                topBar = {
                    TopAppBar(
                        navigationIcon = {
                            IconButton(onClick = { selectedTab = 0 }) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "AI 워크벤치로 돌아가기",
                                )
                            }
                        },
                        title = { Text("네이티브 BLE 제어 (DZZ v1.2.0)", fontWeight = FontWeight.Bold, fontSize = 16.sp) },
                        actions = {
                            TextButton(onClick = { service?.bleManager?.setDemoMode(!uiState.demoMode) }) {
                                Text(if (uiState.demoMode) "데모 ON" else "데모 모드")
                            }
                        },
                    )
                },
            ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(vertical = 12.dp),
        ) {
            // 1. Android 12+ Permissions & App Settings Deep Link
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("1. 권한 설정 (Android 12+)", fontWeight = FontWeight.Bold)
                        Text(permissionStatus, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { permLauncher.launch(requiredPermissions) }) {
                                Text("권한 요청")
                            }
                            OutlinedButton(onClick = {
                                val intent = Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.fromParts("package", context.packageName, null),
                                )
                                context.startActivity(intent)
                            }) {
                                Text("앱 설정 열기")
                            }
                        }
                    }
                }
            }

            // 2. BLE GATT (fa00/ea02/ea01) Status & Scan
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("2. BLE 연결 상태 (fa00 / ea02 / ea01 · 0xED)", fontWeight = FontWeight.Bold)
                        Text(
                            "상태: ${if (uiState.ready) "READY" else if (uiState.connected) "CONNECTED" else "DISCONNECTED"} | MTU: ${uiState.mtuPayload}B",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                        )
                        Text(
                            "FW: ${uiState.firmwareInfo?.version ?: "-"} | 배터리: ${uiState.batteryInfo?.level ?: "-"}% | 미동기화: P${uiState.mediaChanges?.photos ?: 0}/V${uiState.mediaChanges?.videos ?: 0}/A${uiState.mediaChanges?.records ?: 0}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                        )
                        Text("Opus: $opusState ($opusFrames frames) | ${uiState.lastNote}", fontSize = 12.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                if (uiState.scanning) service?.bleManager?.stopScan()
                                else service?.bleManager?.startScan()
                            }) {
                                Text(if (uiState.scanning) "스캔 중지" else "글래스 스캔")
                            }
                            OutlinedButton(onClick = { service?.bleManager?.setDemoMode(!uiState.demoMode) }) {
                                Text(if (uiState.demoMode) "데모 종료" else "시뮬레이션 시작")
                            }
                            if (uiState.connected) {
                                OutlinedButton(onClick = { service?.bleManager?.disconnect() }) {
                                    Text("해제")
                                }
                            }
                        }
                        scanned.take(4).forEach { dev ->
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { dev.device?.let { service?.bleManager?.connect(it) } },
                            ) {
                                Text("${dev.name} (${dev.address}) ${dev.rssi}dBm" + (dev.classicMac?.let { " · BT $it" } ?: ""))
                            }
                        }
                    }
                }
            }

            // 3. Wi-Fi Media Sync & Gemini AI Q&A
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("3. Allwinner Wi-Fi 동기화 & Gemini AI", fontWeight = FontWeight.Bold)
                        OutlinedTextField(
                            value = apiKeyInput,
                            onValueChange = { apiKeyInput = it; service?.saveGeminiApiKey(it) },
                            label = { Text("Gemini API 키 (EncryptedSharedPreferences)") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                        OutlinedTextField(
                            value = voicePrompt,
                            onValueChange = { voicePrompt = it },
                            label = { Text("음성/비전 질의 테스트") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { scope.launch { service?.wifiSyncClient?.requestEnterWifiMode() } }) {
                                Text("Wi-Fi AP(5121)")
                            }
                            Button(onClick = { scope.launch { service?.askGemini(voicePrompt) } }) {
                                Text("Gemini 질의")
                            }
                            OutlinedButton(onClick = { service?.bleManager?.simulateVisualQaMultiPacket() }) {
                                Text("VisualQA 테스트")
                            }
                        }
                        Text(geminiReply, fontSize = 13.sp)
                    }
                }
            }

            // 4. Experimental Shutter / LED Control & Hardware Command Slots
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("4. 실험적 셔터음 · LED 제어 및 명령 실험 슬롯", fontWeight = FontWeight.Bold)
                        Text(
                            "현재 DZZ v1.2.0 분석 기준 셔터음/LED 전용 플래그는 미확정 상태입니다. 실기기 패킷 확인 시 아래 슬롯에 즉시 연결하세요.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("셔터음 무음 (실험 슬롯 · TestSpeaker 4872)", fontSize = 13.sp)
                            Switch(checked = expShutterMute, onCheckedChange = {
                                expShutterMute = it
                                scope.launch {
                                    service?.bleManager?.sendCommand(
                                        KeyCommand.TEST_SPEAKER,
                                        byteArrayOf(if (it) 0 else 1),
                                        "[실험] 셔터음 ${if (it) "무음(0)" else "활성(1)"}",
                                    )
                                }
                            })
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("촬영 LED 표시등 (실험 슬롯 · TestFlashlight 4875)", fontSize = 13.sp)
                            Switch(checked = expLedOn, onCheckedChange = {
                                expLedOn = it
                                scope.launch {
                                    service?.bleManager?.sendCommand(
                                        KeyCommand.TEST_FLASHLIGHT,
                                        byteArrayOf(if (it) 1 else 0),
                                        "[실험] LED ${if (it) "ON(1)" else "OFF(0)"}",
                                    )
                                }
                            })
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                scope.launch {
                                    service?.bleManager?.sendCommand(
                                        KeyCommand.SET_MEDIA_TRIGGER,
                                        DzzPayloads.encodeSetMediaTrigger(MediaTaskType.Photo, true),
                                        "SetMediaTrigger(4622) Photo",
                                    )
                                }
                            }) { Text("사진(4622)") }
                            OutlinedButton(onClick = {
                                scope.launch { service?.bleManager?.sendCommand(KeyCommand.TEST_SPEAKER, byteArrayOf(1)) }
                            }) { Text("스피커(4872)") }
                            OutlinedButton(onClick = {
                                scope.launch { service?.bleManager?.sendCommand(KeyCommand.TEST_FLASHLIGHT, byteArrayOf(1)) }
                            }) { Text("플래시(4875)") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = customCmd,
                                onValueChange = { customCmd = it },
                                label = { Text("Cmd ID") },
                                modifier = Modifier.weight(1f),
                                singleLine = true,
                            )
                            OutlinedTextField(
                                value = customHex,
                                onValueChange = { customHex = it },
                                label = { Text("Hex Payload") },
                                modifier = Modifier.weight(1.5f),
                                singleLine = true,
                            )
                            Button(onClick = {
                                val id = customCmd.toIntOrNull() ?: return@Button
                                scope.launch {
                                    service?.bleManager?.sendCommand(id, customHex.hexToByteArray(), "Custom($id)")
                                }
                            }) { Text("송신") }
                        }
                    }
                }
            }

            // 5. Live 0xED Packet / Log Viewer
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("5. 실시간 0xED 패킷 / 로그 뷰어 (${logs.size})", fontWeight = FontWeight.Bold)
                    TextButton(onClick = { service?.bleManager?.clearLogs() }) { Text("지우기") }
                }
            }

            items(logs) { log ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF0F172A), RoundedCornerShape(10.dp))
                        .padding(10.dp),
                ) {
                    Text(
                        "${log.timestamp} [${log.direction}] ${log.commandName}(${log.keyCommand}) idx=${log.index} flag=0x${"%02X".format(log.flag)} crc=0x${"%02X".format(log.crc8)} ${if (log.crcValid) "OK" else "ERR"}",
                        color = Color(0xFF93C5FD),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                    Text(log.summary, color = Color.White, fontSize = 12.sp)
                    Text(log.hex, color = Color(0xFF94A3B8), fontFamily = FontFamily.Monospace, fontSize = 10.sp)
                }
            }
        }
            }
        }
    }
}
