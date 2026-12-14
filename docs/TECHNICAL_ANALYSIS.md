# tesdeck 실기기 기술 검증 및 아키텍처 분석

> 검증 기준 환경: Samsung Galaxy A56 5G (`SM-A566S`, Exynos 1580 `s5e8855`, `arm64-v8a`), **Android 17 (API 37)**, **One UI 9.0** / 클라이언트 검증: Google Chrome 158 (Linux)

---

## 1. 실기기 검증 요약 (핵심 발견 사항)

### 1.1 Android 17 (API 37) 프레임워크 API 실증
`/system/framework/framework.jar`의 실제 클래스 시그니처와 `com.android.shell`(UID 2000, ADB/Shizuku 권한) 부여 권한을 직접 검증했습니다.

- **`SurfaceControl.createDisplay` 제거 확인:** Android 17에서는 구형 `SurfaceControl.createDisplay` / `setDisplaySurface` 경로가 존재하지 않음.
- **정상 동작하는 공식 내부 경로 확인:**
  - `DisplayManagerGlobal.getInstance().createVirtualDisplay(Context, MediaProjection, VirtualDisplayConfig, VirtualDisplay$Callback, Executor)`
  - `VirtualDisplayConfig$Builder`:
    - `setSurface(Surface)` → `MediaCodec.createInputSurface()`를 직접 연결(Zero-Copy GPU→Encoder 파이프라인)
    - `setFlags(int)` → 신뢰 디스플레이/독립 콘텐츠/시스템 데코레이션 제어
    - `setRequestedRefreshRate(float)` → 컴포지터 레벨에서 목표 FPS(예: 15/30/60fps) 네이티브 제한 가능
    - `setDisplayIdToMirror(int)` → 동일 API로 **독립 가상 디스플레이 모드**와 **물리 화면 미러링 모드(`0`)** 모두 지원 가능
  - `InputManagerGlobal.getInstance().injectInputEvent(InputEvent, int)` + `InputEvent.setDisplayId(int)`
- **Shell / Shizuku 핵심 권한 전부 허용 확인 (`granted=true`):**
  - `ADD_TRUSTED_DISPLAY`, `CAPTURE_VIDEO_OUTPUT`, `READ_FRAME_BUFFER`, `ACCESS_SURFACE_FLINGER`, `INJECT_EVENTS`, `MANAGE_ACTIVITY_TASKS`, `INTERNAL_SYSTEM_WINDOW`, `WRITE_SECURE_SETTINGS`
- **CLI `screenrecord` 한계 확인:**
  - `screenrecord --display-id <VirtualDisplay SF_ID>` 실행 시 `Invalid physical display ID` 오류 반환.
  - 따라서 CLI 래퍼가 아닌 **자체 `VirtualDisplay` + `MediaCodec` 파이프라인**이 필수임.

### 1.2 독립 가상 디스플레이 & 터치 주입 실증 (Samsung One UI 9.0 특이사항)
`1280x800 / 240dpi` 가상 디스플레이를 생성해 앱 실행과 터치 주입을 직접 검증했습니다.

- **물리 화면 독립성 확인:** 가상 디스플레이에서 설정/내비게이션 앱(Tmap 등)을 실행·조작하는 동안 물리 화면(`Display #0`)은 홈 런처 상태를 그대로 유지함.
- **InputFlinger 뷰포트 매핑 확인:** 가상 디스플레이 생성 시 `Viewport VIRTUAL (logicalFrame=[0, 0, 1280, 800])`이 자동 등록되며, `displayId` 타겟 터치 주입이 1:1 픽셀 정확도로 동작함.
- **One UI 9.0 데스크톱 모드(DeX) 자동 활성화 발견:**
  - `FLAG_PRESENTATION | FLAG_TRUSTED` 계열의 보조 디스플레이를 띄우면 One UI 9.0이 `SecondaryLauncher` 및 하단 `DexTaskbarWindow`(높이 56px)와 함께 **프리폼 창 모드**로 앱을 실행함.
  - **설계 시사점:**
    - **옵션 1 (시스템 데코레이션 허용):** 삼성 단말에서는 별도 런처 없이도 하단 태스크바 + 전체화면/멀티윈도우(예: 좌측 내비 + 우측 음악) 활용 가능.
    - **옵션 2 (순수 가상 디스플레이 + 웹 오버레이 바):** `VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS`를 제외하고 앱 자체 런처/웹 UI에 뒤로가기·홈·앱전환 바를 제공하면 삼성 외 단말(Pixel 등)에서도 일관된 전체화면 UX 확보 가능.

### 1.3 하드웨어 인코더 및 대역폭 실측 (`c2.exynos.h264.encoder`)
- **지원 스펙:** `32x32` ~ `4096x2176` (2x2 정렬), `VBR / CBR / CBR-FD`, `1280x720` 실측 108~131fps, `1920x1080` 69~76fps.
- **실측 데이터 전송량 (H.264 하드웨어 인코딩):**
  - 정지 화면 (3초): 13 frames / **99 KB** (~264 Kbps) — 화면 변화 없을 때 프레임 자동 생략.
  - 모션/스크롤 (4초, 2Mbps 설정): 168 frames (42fps) / **561 KB** (~1.12 Mbps).
  - 동일 해상도 PNG/JPEG 프레임 전송 대비 약 **8~10배 이상 대역폭 절감**.
- **클라이언트 코덱 호환성 (Chrome 158 WebCodecs 검증):**
  - `avc1.42E01F` (H.264 Constrained Baseline), `avc1.4D401F` (Main), `avc1.640028` (High) 모두 `VideoDecoder` + `optimizeForLatency: true` 지원.
  - HEVC(`hev1`)는 일부 브라우저/환경에서 미지원 → **H.264(`video/avc`, Constrained Baseline/Main)**가 최우선 표준 코덱.

### 1.4 Wi-Fi 5GHz 핫스팟 및 로컬 VPN 라우팅 원리 실증
- **Wi-Fi SoftAP 확인:** 단말이 5GHz 핫스팟(KR 채널 36~48, 149~165) 및 `WIFI_FEATURE_AP_STA`(Wi-Fi + 핫스팟 동시 구동), `WIFI_FEATURE_LOW_LATENCY`를 지원함.
- **로컬 `VpnService` 사설 IP 우회 메커니즘 실증 (`ip route show table local`):**
  - Android `VpnService.Builder().addAddress(<non-RFC1918 IP>, 32)` 호출 시 Linux 커널이 해당 IP를 **`table local` (우선순위 0: `from all lookup local`)**에 등록함.
  - 핫스팟에 연결된 테슬라 브라우저가 RFC1918 사설 IP가 아닌 가상 주소로 접속하면, 패킷이 핫스팟 게이트웨이(폰)로 유입된 뒤 포워딩/BPF 오프로드보다 먼저 `table local`에 매칭되어 폰 내부 로컬 소켓(`0.0.0.0:<port>`)으로 직접 전달됨.
  - 전체 인터넷 트래픽(`0.0.0.0/0`)을 VPN으로 가로챌 필요가 없어 폰의 일반 인터넷 성능·배터리 영향이 최소화됨.
  - **주의:** Android는 동시 활성 `VpnService`를 1개만 허용하므로, 타 VPN 앱(예: Tailscale, AdGuard 등)과 동시 사용 시 충돌함.

---

## 2. 핵심 아키텍처 제안

```text
┌──────────────────────────────────────────────────────────────────────┐
│ Android (Phase 1: adb app_process / Phase 2: Shizuku UserService)    │
│                                                                      │
│  VirtualDisplayConfig (동적 해상도 협상 + requestedRefreshRate)        │
│         │  Direct GPU Surface (Zero-Copy)                            │
│         ▼                                                            │
│  MediaCodec (video/avc H.264, CBR/VBR, I-frame 1~2s, Low-Latency)    │
│         │  Annex-B / AVCC NAL Units (SPS/PPS + IDR/P)                │
│         ▼                                                            │
│  Embedded HTTP + WebSocket Server (Ktor / Netty)                     │
│         ▲  Normalized Pointer/Touch/Key Events (0.0~1.0)             │
│         │                                                            │
│  InputManagerGlobal.injectInputEvent(event.setDisplayId(vdId))       │
│                                                                      │
│  [Phase 3 Network Layer] Local VpnService (non-RFC1918 IP -> local)  │
└──────────────────────────────────┬───────────────────────────────────┘
                                   │ Phase 1: adb forward (localhost)
                                   │ Phase 3: 5GHz Hotspot + Local VPN
┌──────────────────────────────────▼───────────────────────────────────┐
│ Web Client (PC Chrome / Tesla Chromium Browser)                      │
│                                                                      │
│  1. 접속 시 뷰포트 크기 측정 (clientWidth/Height * DPR * scale) -> 송신  │
│  2. Decoder Auto-Select:                                             │
│     - Secure Context (HTTPS / localhost): WebCodecs VideoDecoder     │
│     - Plain HTTP / Legacy fallback: WASM H.264 (TinyH264/Broadway)   │
│       또는 저부하 JPEG 프레임 폴백 (MCU2 Intel 안정성 옵션)             │
│  3. <canvas> 2D/WebGL2 렌더링 (주행 중 <video> 차단 우회)              │
│  4. PointerEvent / TouchEvent -> 정규화 좌표 WebSocket 역전송          │
└──────────────────────────────────────────────────────────────────────┘
```

### 동적 해상도 협상 (Tesla 브라우저 뷰포트 대응)
테슬라 차량은 모델(3/Y 15.4" 1920x1200, 16" QHD 등) 및 펌웨어의 브라우저 CSS 스케일링(DPR)에 따라 실제 가용 뷰포트 크기가 달라집니다.
- 웹 클라이언트가 접속 및 창 리사이즈(`ResizeObserver`) 시 가용 `<canvas>` 크기를 2의 배수로 정렬해 서버에 전달 → Android 측이 `VirtualDisplay.resize(w, h, dpi)`로 즉시 맞춰 **레터박스 없는 1:1 화질** 제공.

---

## 3. 구현 단계 및 검증 기준

### Phase 1: PC 크롬 PoC (차량 불필요, 최단 경로)
1. **Android Device Daemon (`android-server`):**
   - `adb shell app_process`로 실행되는 경량 DEX/JAR 서버
   - `DisplayManagerGlobal` 가상 디스플레이 생성 + `MediaCodec` H.264 인코딩 + 경량 WebSocket 서버 내장 + `InputManagerGlobal` 터치 주입
2. **Web Client (`web-client`):**
   - Vite + TypeScript(또는 무빌드 순수 HTML/TS) `<canvas>` 뷰어
   - `WebCodecs VideoDecoder` (H.264) + 터치/드래그/핀치줌/키보드 역전송 + 지연시간(ms)/FPS/비트레이트 HUD
3. **완료 기준:**
   - `adb forward tcp:8080 tcp:8080` → `http://localhost:8080` 접속
   - 폰 본체 화면과 독립적으로 Tmap/Chrome 실행 및 터치 조작 가능
   - End-to-End 지연시간 < 150ms, 30fps 안정 유지

### Phase 2: Android 앱화 (`Shizuku` 통합)
- `Shizuku` `UserService`로 Phase 1 데몬을 폰 단독 실행 (PC `adb` 불필요)
- 앱 런처(가상 디스플레이에 띄울 즐겨찾기 앱 선택), 해상도/DPI/FPS/비트레이트 프리셋(MCU2 저부하 / MCU3 고화질) UI

### Phase 3: 테슬라 실차 진입 레이어
- 로컬 `VpnService` 구현 (가상 공인 IP 바인딩)
- HTTP(WASM H.264 폴백) vs HTTPS(개인 도메인 + DNS-01 TLS + WebCodecs) 선택 지원
- 주행 중 연결 끊김 자동 재연결 및 키프레임(`PARAMETER_KEY_REQUEST_SYNC_FRAME`) 즉시 재요청

---

## 4. 착수 전 결정 필요 항목

1. **디스플레이 데코레이션 모드:**
   - 삼성 One UI 9.0 기본 태스크바/멀티윈도우 활용 vs 순수 전체화면 가상 디스플레이 + 자체 웹 오버레이 바
2. **HTTP vs HTTPS(WebCodecs) 실차 전략:**
   - 무설정 HTTP(`WASM H.264` 디코더 우선) vs 개인 도메인 HTTPS(`WebCodecs` 하드웨어 가속) vs **하이브리드 자동 선택(권장)**
3. **Phase 1 빌드 툴체인:**
   - 현재 개발 머신에 `node`/`python3`/`docker`/`adb`/`google-chrome`은 설치되어 있으나 `JDK` 및 `Android SDK`는 미설치 → 로컬 JDK+Android cmdline-tools 설치 vs Docker 기반 Android 빌드 컨테이너 사용
4. **모노레포 기술 스택:**
   - Android: Kotlin + Gradle (Phase 1 서버 모듈 + Phase 2 앱 모듈 분리)
   - Web: TypeScript + Vite (단일 정적 번들로 Android `assets/`에 직접 내장 가능)
