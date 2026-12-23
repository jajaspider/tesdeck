# tesdeck

Android 가상 디스플레이(Virtual Display)를 테슬라 차량 내장 브라우저(및 일반 크롬 브라우저)에 무선으로 띄우고 터치로 제어하는 단독 실행 Android 앱입니다.

## 핵심 특징
- **단독 실행 Android 앱 (별도 권한 앱 불필요):**
  - Android 11+ **무선 디버깅 페어링·클라이언트**를 앱에 직접 내장 (`libadb-android` + `Conscrypt`)
  - 개발자 옵션 / 무선 디버깅 상태를 실시간 자동 감지하고, 상단 알림창에서 **6자리 페어링 코드**만 입력하면 최초 1회 페어링 완료
- **범용 독립 가상 디스플레이 (1-A / 4-A):**
  - 스마트폰 본체 화면을 끄거나 다른 앱을 쓰면서도 테슬라에 별개의 `VirtualDisplay`(최대 **`1920×1200` Tesla FHD+**)로 내비게이션·앱 실행
  - 차량용 웹 UI 컨트롤 바 제공 (뒤로 / 홈 / 최근 앱 스위처 / 설치 앱 자동 감지 + 아이콘 실행기 / 한글·영문 키보드 입력 / 실시간 UI 크기(DPI) 4단계 조절 / `--mirror` · `--decor` 토글)
- **하이브리드 `<canvas>` 디코더 (2-A):** 주행 중 `<video>` 차단을 우회하기 위해 `<canvas>` 전용 렌더링 사용
  - Secure Context (`localhost` / HTTPS): **WebCodecs (`VideoDecoder`)** 하드웨어 가속 자동 선택
  - 평문 HTTP: **WASM H.264 (`TinyH264`)** + WebGL YUV420→RGB 소프트웨어 디코더 자동 폴백
- **테슬라 원터치 접속 & 커스텀 HTTPS 자동 갱신:**
  - `tesdeck 시작` 버튼 한 번으로 스트리밍 엔진과 테슬라용 로컬 VPN(`7.7.7.7/32`)을 함께 켜고 끔
  - 원격 HTTPS `.p12` 자동 갱신(만료 15일 이내 자동 교체) 및 수동 `.p12` 가져오기 지원
- **차량 블루투스 자동화:**
  - 페어링된 블루투스 기기 중 차량을 선택해 두면 **승차 시** 엔진 기동 → Wi-Fi 끄기 → 모바일 데이터 켜기 → 모바일 핫스팟 켜기 → 로컬 VPN 켜기 자동 실행
  - **하차(블루투스 해제) 시** 10초 유예 후 핫스팟·로컬 VPN·엔진 종료 및 Wi-Fi 자동 복구

## 프로젝트 구조
- `android-server/`: Android 14–17 공용 코어 엔진 (`TesdeckEngine`, `VirtualDisplayController`, `VideoEncoder`, `InputController`, `DeviceNetworkController`, `WebServer`, `ServerMain`)
- `android-app/`: Kotlin + Gradle Android 정식 앱 (`TesdeckAdbManager`, `AdbPairingService`, `TesdeckForegroundService`, `TesdeckVpnService`, `TlsCertManager`, `CarBluetoothReceiver`, Material3 UI, `web-client/dist` 자동 번들링)
- `web-client/`: TypeScript + Vite `<canvas>` 하이브리드 디코더 및 차량용 플로팅 컨트롤 UI
- `scripts/build-apk.sh`: `web-client` 빌드 + `app-debug.apk` 원클릭 빌드 스크립트
- `scripts/renew-tls-cert.sh`: 서버/cron용 Let's Encrypt DNS-01 갱신 및 `.p12` 패키징 도우미
- `scripts/run-poc.sh`: Phase 1 PC Chrome + ADB CLI 빠른 테스트 스크립트
- `docs/TESLA_SETUP_GUIDE.md`: 테슬라 실차 설정·원격 HTTPS 자동 갱신 가이드
- `docs/TECHNICAL_ANALYSIS.md`: 실기기(Android 17 / One UI 9.0) 기술 검증 및 아키텍처 문서

## 빌드 및 설치

### 사전 요구사항
- OpenJDK 17 (`JAVA_HOME`, 기본 탐색: `~/Android/jdk-17`)
- Android SDK `platforms;android-35`, `build-tools;35.0.0` (`ANDROID_HOME`, 기본 탐색: `~/Android/Sdk`)
- Node.js 18+

### APK 빌드 및 설치
```bash
cd web-client && npm install && cd ..
./scripts/build-apk.sh
adb install -r android-app/app/build/outputs/apk/debug/app-debug.apk
```

### 앱 최초 사용 방법
1. 폰에서 **tesdeck** 실행 → 상단 **기기 연결 권한** 안내에 따라 개발자 옵션 / 무선 디버깅 활성화
2. **`무선 페어링 시작`** 클릭 → 무선 디버깅의 *페어링 코드로 기기 페어링* 선택 → 상단 알림창에 6자리 코드 입력 (최초 1회)
3. **`tesdeck 시작`** 클릭 (서버 + 테슬라용 로컬 VPN 자동 활성화) → 테슬라 브라우저에서 `http://7.7.7.7:8080` 또는 커스텀 `https://<도메인>:8443` 접속
4. *(선택)* **차량 블루투스 자동화** 카드에서 차량 기기를 선택해 승차/하차 자동화 활성화

자세한 테슬라 실차 설정 및 HTTPS(`WebCodecs`) 구성은 [테슬라 실차 설정 가이드](docs/TESLA_SETUP_GUIDE.md)를 참고하세요.

## 개발 단계
1. **Phase 1 — PC Chrome PoC (완료):** `VirtualDisplay` + H.264 WebSocket + `<canvas>` 하이브리드 디코더 + 키보드/앱 아이콘/최근 앱 스위처
2. **Phase 2 — 단독 실행 Android 앱 (완료):** 내장 Android 11+ 무선 디버깅 페어링·클라이언트 + 개발자 옵션 자동 감지 마법사 + 웹 에셋 APK 내장
3. **Phase 3 — 테슬라 실차 진입 레이어 (완료):** 원터치 로컬 `VpnService` 사설 IP 우회 + 커스텀 HTTPS/WSS(`.p12` 원격 자동 갱신) + `1920×1200` FHD+ / 실시간 DPI 조절 + 주행 중 재연결 복원력
4. **Phase 4 — 차량 블루투스 자동화 (완료):** 차량 블루투스 기기 선택 + 승차/하차 시 Wi-Fi · 모바일 데이터 · 핫스팟 · 로컬 VPN · 서버 자동 제어

## 브랜치 전략
- `develop`: 기본 개발 브랜치
