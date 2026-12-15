# tesdeck

Android 가상 디스플레이(Virtual Display)를 테슬라 차량 내장 브라우저(및 일반 크롬 브라우저)에 무선으로 띄우고 터치로 제어하는 프로젝트입니다.

## 핵심 특징
- **차량 없는 선행 개발(Phase 1 PoC):** PC 크롬(`http://localhost:8080`) + ADB 환경에서 독립 가상 디스플레이 송출·디코딩·양방향 터치 제어 검증
- **범용 독립 가상 디스플레이 (1-A / 4-A):** 스마트폰 본체 화면과 별개의 `VirtualDisplay`에 앱(내비게이션 등)을 실행하고 웹 컨트롤 바 제공 (물리 화면 미러링 `--mirror` / 시스템 태스크바 `--decor` 토글 지원)
- **하이브리드 `<canvas>` 디코더 (2-A):** 주행 중 `<video>` 차단을 우회하기 위해 `<canvas>` 전용 렌더링 사용
  - Secure Context (`localhost` / HTTPS): **WebCodecs (`VideoDecoder`)** 하드웨어 가속 자동 선택
  - 평문 HTTP: **WASM H.264 (`TinyH264`)** 소프트웨어 디코더 자동 폴백

## 프로젝트 구조
- `android-server/`: Android 14–17(`DisplayManagerGlobal` + `VirtualDisplayConfig` + `MediaCodec` H.264 + `InputManagerGlobal` + 내장 HTTP/WebSocket 서버) 경량 DEX 데몬
- `web-client/`: TypeScript + Vite `<canvas>` 하이브리드 디코더 및 차량용 플로팅 컨트롤 UI
- `scripts/run-poc.sh`: 빌드 → 기기 배포 → 포트 포워딩 → 실행 원클릭 스크립트
- `docs/TECHNICAL_ANALYSIS.md`: 실기기(Android 17 / One UI 9.0) 기술 검증 및 아키텍처 문서

## Phase 1 빠른 실행 (PC Chrome + ADB)

### 사전 요구사항
- OpenJDK 17 (`JAVA_HOME`, 기본 탐색: `~/Android/jdk-17`)
- Android SDK `platforms;android-35` 및 `build-tools;35.0.0` (`ANDROID_HOME`, 기본 탐색: `~/Android/Sdk`)
- Node.js 18+ 및 `adb` 연결된 안드로이드 기기

### 실행
```bash
cd web-client && npm install && cd ..
./scripts/run-poc.sh --launch com.android.settings
```

실행 후 PC 크롬에서 아래 주소로 접속합니다:
- 기본 (WebCodecs 자동 선택): `http://localhost:8080`
- WASM H.264 폴백 테스트: `http://localhost:8080/?decoder=wasm`
- 물리 화면 미러링 모드: `./scripts/run-poc.sh --mirror`

## 개발 단계
1. **Phase 1 — PC Chrome PoC:** `adb` + `VirtualDisplay` + H.264 WebSocket + `<canvas>` 하이브리드 디코더 & 터치 제어
2. **Phase 2 — Android 앱화:** `Shizuku` 연동으로 PC 없이 폰 단독 구동
3. **Phase 3 — 테슬라 실차 진입 레이어:** 로컬 `VpnService` 사설 IP 우회 + 5GHz 핫스팟 + 주행 안정성 튜닝

## 브랜치 전략
- `develop`: 기본 개발 브랜치
