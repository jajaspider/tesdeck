# tesdeck 테슬라 실차 설정 가이드 (Phase 3)

테슬라 내장 웹 브라우저는 보안 정책상 **`192.168.x.x`, `10.x.x.x` 같은 로컬 사설 IP 직접 접속을 차단**하고, **주행(D/R) 중 `<video>` 태그 재생을 중단**합니다.
`tesdeck`은 `<canvas>` 전용 하이브리드 디코더와 온디바이스 로컬 `VpnService`로 이 두 가지 제약을 모두 우회합니다.

---

## 1. 차량 및 스마트폰 공통 사전 설정

1. **스마트폰 모바일 데이터(셀룰러) + 5GHz 핫스팟 활성화**
   - 핫스팟 라우팅이 정상 동작하려면 **모바일 데이터(LTE/5G)가 켜져 있어야** 합니다.
   - 2.4GHz 대역은 차량 블루투스 오디오와 간섭이 심하므로 반드시 **5GHz 대역**으로 설정하세요.
2. **테슬라 Wi-Fi 연결 및 주행 중 유지 설정**
   - 테슬라 Wi-Fi 설정에서 스마트폰 핫스팟에 연결합니다.
   - 해당 Wi-Fi 네트워크 세부 설정에서 **"주행 중 연결 유지 (Remain Connected in Drive)"** 옵션을 반드시 켜세요.
3. **오디오 연결**
   - `tesdeck`은 초저지연 영상/터치에 집중하며, 오디오는 기존처럼 **스마트폰 ↔ 테슬라 블루투스**로 출력합니다.
4. **Shizuku 실행 및 권한 허용**
   - 스마트폰에서 `Shizuku` 서비스가 실행 중이어야 하며, 최초 1회 `tesdeck` 앱에서 **Shizuku 권한 허용**을 완료합니다.

---

## 2. 모드 A — 무설정 HTTP 모드 (가장 간단, 도메인/인증서 불필요)

1. `tesdeck` 앱에서 **테슬라 로컬 VPN** 카드의 가상 IP(기본값 `7.7.7.7`) 확인 후 **로컬 VPN 켜기** 클릭 (최초 1회 VPN 권한 승인).
   - *참고: 외부 서버를 거치지 않는 순수 로컬 `/32` 라우팅이지만, Android 정책상 기존 VPN 앱(Tailscale 등)은 일시 해제됩니다.*
2. **tesdeck 시작** 클릭.
3. 테슬라 내장 브라우저 주소창에 아래 주소 입력 후 **북마크 저장**:
   ```text
   http://7.7.7.7:8080
   ```
4. 평문 HTTP 환경이므로 웹 클라이언트가 자동으로 **WASM (`TinyH264`)** 디코더를 선택해 주행 중에도 `<canvas>`로 안정 렌더링합니다.

---

## 3. 모드 B — 커스텀 HTTPS 모드 (WebCodecs 하드웨어 가속)

테슬라 브라우저에서 최고 화질·최저 CPU 점유율의 **WebCodecs 하드웨어 디코딩**을 쓰려면 Secure Context(`https://`)가 필요합니다. 개인 도메인 1개가 있으면 약 10~15분 만에 세팅할 수 있습니다.

### 3.1 DNS A 레코드 등록
보유한 도메인 DNS(예: Cloudflare 무료)에 아래 `A` 레코드를 추가합니다 (프록시 OFF / DNS Only):
```text
local.example.com   A   7.7.7.7
```

### 3.2 Let's Encrypt DNS-01 인증서 발급 및 `.p12` 변환
`acme.sh`를 사용하면 외부 공인 서버 없이도 DNS-01 챌린지로 정식 공인 TLS 인증서를 발급받을 수 있습니다.

```bash
# 1) DNS-01로 인증서 발급 (Cloudflare 예시)
export CF_Token="<your_cloudflare_dns_api_token>"
acme.sh --issue --dns dns_cf -d local.example.com --keylength ec-256

# 2) Android 앱 로드용 PKCS#12 (.p12) 패키징
openssl pkcs12 -export \
  -inkey ~/.acme.sh/local.example.com_ecc/local.example.com.key \
  -in ~/.acme.sh/local.example.com_ecc/fullchain.cer \
  -out tesdeck.p12 \
  -passout pass:your_cert_password
```

> **보안 주의:** 발급받은 `tesdeck.p12` 개인키 파일은 절대 공개 Git 저장소나 외부에 공유하지 마세요. `tesdeck` 앱은 가져온 `.p12`를 앱 전용 비공개 저장소(`0600`)에만 보관합니다.

### 3.3 `tesdeck` 앱 등록 및 접속
1. `tesdeck.p12` 파일을 스마트폰으로 복사합니다.
2. `tesdeck` 앱의 **커스텀 HTTPS / WSS** 카드에서:
   - 개인 도메인: `local.example.com`
   - 비밀번호: `.p12` 생성 시 지정한 비밀번호
   - TLS 포트: `8443` (기본값)
   - **`.p12 인증서 가져오기`** 클릭해 `tesdeck.p12` 선택 → 인증서 만료일이 녹색으로 표시되면 완료!
3. **로컬 VPN 켜기 (`7.7.7.7`)** + **tesdeck 시작** 클릭.
4. 테슬라 브라우저에서 접속 및 북마크:
   ```text
   https://local.example.com:8443
   ```
   우상단 HUD 배지가 녹색 **`WebCodecs`**로 표시되면 하드웨어 가속 디코딩이 동작 중입니다.

---

## 4. 차량 MCU별 권장 프리셋

| 차량 인포테인먼트 | 권장 프리셋 | 비고 |
| :--- | :--- | :--- |
| **Intel Atom (MCU2)** | `MCU2 Eco` (`1024×640 · 15fps · 1.5Mbps`) | 브라우저 메모리/CPU 안정성 최우선 |
| **AMD Ryzen (MCU3)** | `Balanced` (`1280×800 · 30fps · 4Mbps`) 또는 `MCU3 Crisp` (`60fps`) | HTTPS + WebCodecs 조합 시 가장 쾌적 |
