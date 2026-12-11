# Hoyas Direct AI Glasses 컴패니언 앱 (Jieli / Allwinner · DZZ v1.2.0)

## 패키지 및 파일 구조
- `.github/workflows/build-apk.yml`: Android Studio 없이 GitHub 클라우드에서 자동으로 `.apk`를 빌드하는 GitHub Actions 워크플로우
- `app/src/main/AndroidManifest.xml`: Android 12+ BLE/Wi-Fi/카메라/마이크 권한, `usesCleartextTraffic="true"`, `networkSecurityConfig`, `connectedDevice|microphone` 포그라운드 서비스, `FileProvider`
- `app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml` 및 `res/drawable/ic_launcher_*.xml`: Adaptive 런처 아이콘 (외부 PNG 없이 즉시 컴파일)
- `app/src/main/res/xml/network_security_config.xml`: Allwinner 로컬 SoftAP HTTP 허용 설정
- `app/src/main/res/xml/file_paths.xml`: 다운로드·공유용 안전한 미디어/디버그 파일 경로
- `app/src/main/java/com/example/aiglassesdirect/DirectDeviceConfig.kt`: `fa00`/`ea02`/`ea01` UUID, 스캔 UUID(`0324`/`0424`/`0425`), 제조사 ID(`47138`/`65535`), SoftAP 및 WebView URL 설정
- `app/src/main/java/com/example/aiglassesdirect/DzzEdPacketCodec.kt`: `0xED` 패킷 코덱(`MAX_PAYLOAD_PER_PACKET = 192`), CRC8(`0xFF` / LSB-first `0xB8`), `CMDMaker`, `JieliBluetoothAccept` 멀티패킷 재조립기, 전체 `KeyCommand(4097..5383)` 인코더/디코더
- `app/src/main/java/com/example/aiglassesdirect/BleGlassManager.kt`: 스캔/연결, Notify + MTU(`mtu - 3`, 기본 20) + 200ms 딜레이 후 10단계 `initDevice()`, `gatt.refresh()` + 5초 자동 재연결, 시뮬레이션(데모) 모드 및 `0xED` 로그 스트림
- `app/src/main/java/com/example/aiglassesdirect/WifiMediaSyncClient.kt`: `AllwinnerEnterWifiMode(5121)` 32B 고정 패딩, `AllwinnerMediaServiceInfo(5124)` URL 파싱, `media.config` 동기화 및 `AllwinnerResourceDownloaded(5132)`
- `app/src/main/java/com/example/aiglassesdirect/OpusAudioPipeline.kt`: `RecordControl(4613)` / `RecordData(4614)` 상태 머신(`Idle -> Start -> Recording -> Stop`), PCM 콜백, `.opus.frames`/`.pcm` 디버그 덤프
- `app/src/main/java/com/example/aiglassesdirect/GeminiGlassService.kt`: `connectedDevice|microphone` 포그라운드 서비스, `VisualQA`/`PhotoRecognition` + `IntentImageData(4619)` -> Gemini API 짧은 한국어 음성 응답
- `app/src/main/java/com/example/aiglassesdirect/MainScreen.kt` & `MainActivity.kt`: Jetpack Compose 듀얼 탭 UI (AI 워크벤치 WebView + 네이티브 BLE DZZ 제어)

## 방법 1. GitHub Actions로 PC 설치 없이 APK 자동 빌드 (추천)
1. GitHub에 새 저장소(Public 또는 Private)를 생성합니다.
2. 이 ZIP의 압축을 푼 뒤 모든 파일(`.github/workflows/build-apk.yml` 포함)을 저장소 루트에 업로드(Push)합니다.
3. 저장소 상단 **[Actions]** 탭으로 이동하면 `Build Hoyas Direct AI APK` 워크플로우가 자동 실행됩니다. (수동 실행은 **Run workflow** 클릭)
4. 약 3~5분 뒤 초록색 체크 표시가 뜨면 해당 실행 기록을 클릭하고 하단 **Artifacts**에서 `Hoyas-Direct-AI-Glasses-APK`를 다운로드합니다.
5. 다운로드한 ZIP 안의 `Hoyas-Direct-AI-Glasses.apk`를 스마트폰으로 옮겨 설치합니다.

## 방법 2. Android Studio에서 로컬 APK 빌드
1. ZIP 압축 해제 후 Android Studio (JDK 17, compileSdk 35)에서 폴더 열기
2. Gradle Sync 완료 후 `Build -> Build Bundle(s) / APK(s) -> Build APK(s)` 실행
3. `app/build/outputs/apk/debug/app-debug.apk` 파일을 스마트폰에 복사해 설치
