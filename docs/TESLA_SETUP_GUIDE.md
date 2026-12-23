# tesdeck 테슬라 실차 설정 가이드

테슬라 내장 웹 브라우저는 보안 정책상 **`192.168.x.x`, `10.x.x.x` 같은 로컬 사설 IP 직접 접속을 차단**하고, **주행(D/R) 중 `<video>` 태그 재생을 중단**합니다.
`tesdeck`은 `<canvas>` 전용 하이브리드 디코더와 온디바이스 로컬 `VpnService`로 이 두 가지 제약을 모두 우회합니다.

---

## 1. 차량 및 스마트폰 공통 사전 설정

1. **스마트폰 모바일 데이터(셀룰러) + 5GHz 핫스팟 활성화**
   - 핫스팟 라우팅이 정상 동작하려면 **모바일 데이터(LTE/5G)가 켜져 있어야** 합니다.
   - 2.4GHz 대역은 차량 블루투스 오디오와 간섭이 심하므로 반드시 **5GHz 대역**으로 설정하세요.
   - *(차량 블루투스 자동화를 켜두면 승차 시 Wi-Fi 끄기 · 모바일 데이터 켜기 · 핫스팟 켜기 · 로컬 VPN · 서버 시작이 자동으로 처리됩니다.)*
2. **테슬라 Wi-Fi 연결 및 주행 중 유지 설정**
   - 테슬라 Wi-Fi 설정에서 스마트폰 핫스팟에 연결합니다.
   - 해당 Wi-Fi 네트워크 세부 설정에서 **"주행 중 연결 유지 (Remain Connected in Drive)"** 옵션을 반드시 켜세요.
3. **오디오 연결**
   - `tesdeck`은 초저지연 영상/터치에 집중하며, 오디오는 기존처럼 **스마트폰 ↔ 테슬라 블루투스**로 출력합니다.
4. **최초 1회 기기 연결 권한 (무선 디버깅 페어링)**
   - 별도 외부 앱 없이 `tesdeck` 상단 **기기 연결 권한** 카드에서 **`무선 페어링 시작`** → 개발자 옵션 › 무선 디버깅 › *페어링 코드로 기기 페어링* → 상단 알림창에 6자리 코드를 입력하면 완료됩니다.

---

## 2. 모드 A — 무설정 HTTP 모드 (가장 간단, 도메인/인증서 불필요)

1. `tesdeck` 앱에서 **`tesdeck 시작`** 클릭 (테슬라용 로컬 VPN `7.7.7.7/32`이 함께 자동 활성화되며, 최초 1회 VPN 권한 승인이 필요합니다).
   - *참고: 외부 서버를 거치지 않는 순수 로컬 `/32` 라우팅이지만, Android 정책상 기존 VPN 앱은 일시 해제됩니다. PC Wi-Fi 테스트 등 VPN이 필요 없을 때는 하단 `고급 설정`에서 자동 VPN을 끌 수 있습니다.*
2. 테슬라 내장 브라우저 주소창에 아래 주소 입력 후 **북마크 저장**:
   ```text
   http://7.7.7.7:8080
   ```
3. 평문 HTTP 환경이므로 웹 클라이언트가 자동으로 **WASM (`TinyH264`)** 디코더를 선택해 주행 중에도 `<canvas>`로 안정 렌더링합니다.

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

### 3.3 `tesdeck` 앱 등록 및 접속 (수동 또는 원격 자동 갱신)

#### 방법 A: 원격 자동 갱신 (권장 — 90일마다 APK 재빌드/수동 복사 불필요)
개인 서버에서 `scripts/renew-tls-cert.sh`를 cron으로 주기 실행해 최신 `.p12`를 생성하고, **Bearer 토큰으로 보호된 HTTPS 엔드포인트**로 서빙합니다.

```bash
# 서버 cron 예시 (매주 일요일 새벽 4시 체크 — 만료 30일 이내일 때만 갱신)
0 4 * * 0 DOMAIN="tesdeck.example.com" \
  P12_PASSWORD="<strong-p12-password>" \
  OUT_P12="/var/www/tesdeck-cert/tesdeck.p12" \
  CERTBOT_DNS_ARGS="--dns-cloudflare --dns-cloudflare-credentials /root/.secrets/cloudflare.ini" \
  /path/to/tesdeck/scripts/renew-tls-cert.sh
```

Nginx Bearer 토큰 보호 예시:
```nginx
location = /tesdeck-cert/tesdeck.p12 {
    if ($http_authorization != "Bearer <YOUR_LONG_RANDOM_TOKEN>") {
        return 403;
    }
    alias /var/www/tesdeck-cert/tesdeck.p12;
    default_type application/x-pkcs12;
    add_header Cache-Control "no-store";
}
```

그다음 `tesdeck` 앱의 **커스텀 HTTPS / WSS** 카드에 아래 값을 한 번만 입력하고 **`원격 갱신`**을 누릅니다(또는 `.gitignore`된 `android-app/local.properties`에 `tesdeck.tls.*`로 지정해 빌드 시 기본값으로 주입):
- 개인 도메인: `tesdeck.example.com` (Cloudflare DNS는 반드시 **DNS 전용 / 회색 구름**, A 레코드 `7.7.7.7`)
- 원격 `.p12` 자동 갱신 URL: `https://example.com/tesdeck-cert/tesdeck.p12`
- 원격 Bearer 토큰: `<YOUR_LONG_RANDOM_TOKEN>`
- `.p12` 비밀번호 / 포트(`8443`)

이후 앱이나 서버가 시작될 때마다 만료일을 자동 확인해 **만료 15일 이내**면 백그라운드에서 최신 인증서로 자동 교체합니다.

#### 방법 B: 수동 `.p12` 파일 가져오기
1. `tesdeck.p12` 파일을 스마트폰으로 복사합니다.
2. `tesdeck` 앱의 **커스텀 HTTPS / WSS** 카드에서 도메인/비밀번호/포트(`8443`) 입력 후 **`.p12 선택`**을 눌러 파일을 등록합니다.

### 3.4 테슬라 브라우저 접속
1. **`tesdeck 시작`** 클릭 (서버 + 로컬 VPN `7.7.7.7`이 한 번에 켜집니다).
2. 테슬라 브라우저에서 접속 및 북마크:
   ```text
   https://tesdeck.example.com:8443
   ```
   우상단 HUD 배지가 녹색 **`WebCodecs`**로 표시되면 하드웨어 가속 디코딩이 동작 중입니다.

---

## 4. 차량 MCU별 권장 프리셋

| 차량 인포테인먼트 | 권장 프리셋 | 비고 |
| :--- | :--- | :--- |
| **Intel Atom (MCU2)** | `MCU2 Eco` (`1024×640 · 15fps · 1.5Mbps`) | 브라우저 메모리/CPU 안정성 최우선 |
| **AMD Ryzen (MCU3)** | `Crisp Wide` (`1600×1000 · 30fps`) 또는 `Tesla FHD+` (`1920×1200 · 30~60fps`) | HTTPS + WebCodecs 조합 시 가장 쾌적, `⚙ 설정`에서 UI 크기(DPI) 실시간 조절 가능 |
