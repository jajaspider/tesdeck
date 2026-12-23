# tesdeck

Android 가상 디스플레이(Virtual Display)를 테슬라 차량 내장 브라우저(및 일반 크롬 브라우저)에 무선으로 띄우고 터치로 제어하는 프로젝트입니다.

## 핵심 특징
- **단독 실행 Android 앱 (Phase 2 — Shizuku):** PC·ADB 없이 스마트폰에 APK 설치 후 `Shizuku` 권한으로 독립 가상 디스플레이 + 내장 웹 서버 구동 (`web-client` 번들 APK 내장)
- **범용 독립 가상 디스플레이 (1-A / 4-A):** 스마트폰 본체 화면과 별개의 `VirtualDisplay`에 앱(내비게이션 등)을 실행하고, 웹 UI 컨트롤 바(뒤로/홈/최근앱 스위처/84개 앱 실행기/키보드 입력) 제공 (`--mirror` 물리 미러링 및 `--decor` 시스템 태스크바 토글 지원)
- **하이브리드 `<canvas>` 디코더 (2-A):** 주행 중 `<video>` 차단을 우회하기 위해 `<canvas>` 전용 렌더링 사용
  - Secure Context (`localhost` / HTTPS): **WebCodecs (`VideoDecoder`)** 하드웨어 가속 자동 선택
  - 평문 HTTP: **WASM H.264 (`TinyH264`)** + WebGL YUV420→RGB 소프트웨어 디코더 자동 폴백

## 프로젝트 구조
- `android-server/`: Android 14–17(`DisplayManagerGlobal` + `VirtualDisplayConfig` + `MediaCodec` H.264 + `InputManagerGlobal` + 내장 HTTP/WebSocket 서버) 공용 코어 엔진 (`TesdeckEngine`) 및 Phase 1 CLI 진입점 (`ServerMain`)
- `android-app/`: Kotlin + Gradle Android 정식 앱 (`Shizuku UserService`, `TesdeckForegroundService`, Material3 UI, `web-client/dist` 자동 번들링)
- `web-client/`: TypeScript + Vite `<canvas>` 하이브리드 디코더 및 차량용 플로팅 컨트롤 UI
- `scripts/build-apk.sh`: `web-client` 빌드 + `app-debug.apk` 원클릭 빌드 스크립트
- `scripts/run-poc.sh`: Phase 1 ADB CLI 빠른 테스트 스크립트
- `docs/TECHNICAL_ANALYSIS.md`: 실기기(Android 17 / One UI 9.0) 기술 검증 및 아키텍처 문서

## Phase 2 실행 (Android APK + Shizuku 단독 실행)

### 사전 요구사항
- OpenJDK 17 (`JAVA_HOME`, 기본 탐색: `~/Android/jdk-17`)
- Android SDK `platforms;android-35`, `build-tools;35.0.0` (`ANDROID_HOME`, 기본 탐색: `~/Android/Sdk`)
- Node.js 18+
- 스마트폰에 **Shizuku** 설치 및 실행 상태

### APK 빌드 및 설치
```bash
cd web-client && npm install && cd ..
./scripts/build-apk.sh
adb install -r android-app/app/build/outputs/apk/debug/app-debug.apk
```
설치 후 폰에서 **tesdeck** 앱 실행 → **Shizuku 권한 허용** → **tesdeck 시작**을 누르면 표시되는 주소(`http://<IP>:8080`)로 브라우저에서 바로 접속할 수 있습니다.

## Phase 1 실행 (PC Chrome + ADB CLI PoC)
```bash
./scripts/run-poc.sh --launch com.android.settings
```
- WebCodecs 모드: `http://localhost:8080`
- WASM HTTP 폴백 테스트: `http://localhost:8080/?decoder=wasm`

## 개발 단계
1. **Phase 1 — PC Chrome PoC (완료):** `adb` + `VirtualDisplay` + H.264 WebSocket + `<canvas>` 하이브리드 디코더 + 키보드/앱 아이콘/최근 앱 스위처
2. **Phase 2 — Android 정식 앱 + Shizuku (완료):** PC 없이 폰 단독 구동 APK + `Shizuku UserService` + 웹 에셋 내장
3. **Phase 3 — 테슬라 실차 진입 레이어 (완료):** 로컬 `VpnService` 사설 IP 우회 + 커스텀 HTTPS/WSS(`.p12`) `WebCodecs` 지원 + 주행 중 재연결 복원력 ([테슬라 실차 설정 가이드](docs/TESLA_SETUP_GUIDE.md))

## 브랜치 전략
- `develop`: 기본 개발 브랜치
