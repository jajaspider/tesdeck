#!/usr/bin/env bash
set -euo pipefail

# Generic Let's Encrypt DNS-01 renewal & PKCS#12 (.p12) packaging helper for tesdeck.
# Runs on your own server/cron so private keys and DNS API tokens never live inside the Android APK.
#
# Usage (example with Cloudflare DNS plugin):
#   DOMAIN="tesdeck.example.com" \
#   P12_PASSWORD="your-strong-p12-password" \
#   OUT_P12="/var/www/tesdeck-cert/tesdeck.p12" \
#   CERTBOT_DNS_ARGS="--dns-cloudflare --dns-cloudflare-credentials /root/.secrets/cloudflare.ini" \
#   ./scripts/renew-tls-cert.sh
#
# Usage (export-only from already-renewed certbot live dir):
#   SKIP_CERTBOT=1 DOMAIN="tesdeck.example.com" P12_PASSWORD="..." OUT_P12="..." ./scripts/renew-tls-cert.sh

DOMAIN="${DOMAIN:?Set DOMAIN (e.g. tesdeck.example.com)}"
P12_PASSWORD="${P12_PASSWORD:?Set P12_PASSWORD for the PKCS#12 archive}"
OUT_P12="${OUT_P12:?Set OUT_P12 destination path (e.g. /var/www/tesdeck-cert/tesdeck.p12)}"
CERTBOT_EMAIL="${CERTBOT_EMAIL:-}"
CERTBOT_DNS_ARGS="${CERTBOT_DNS_ARGS:-}"
SKIP_CERTBOT="${SKIP_CERTBOT:-0}"

if [[ "$SKIP_CERTBOT" != "1" ]]; then
  if ! command -v certbot >/dev/null 2>&1; then
    echo "[tesdeck] certbot not found. Install certbot (+ your DNS plugin) first." >&2
    exit 1
  fi
  EMAIL_FLAG="--register-unsafely-without-email"
  if [[ -n "$CERTBOT_EMAIL" ]]; then
    EMAIL_FLAG="--email $CERTBOT_EMAIL"
  fi
  # shellcheck disable=SC2086
  certbot certonly --non-interactive --agree-tos $EMAIL_FLAG \
    $CERTBOT_DNS_ARGS \
    --keep-until-expiring \
    -d "$DOMAIN"
fi

LIVE_DIR="/etc/letsencrypt/live/${DOMAIN}"
if [[ ! -r "${LIVE_DIR}/fullchain.pem" || ! -r "${LIVE_DIR}/privkey.pem" ]]; then
  echo "[tesdeck] Missing certificate files in ${LIVE_DIR}" >&2
  exit 1
fi

mkdir -p "$(dirname "$OUT_P12")"
TMP_P12="${OUT_P12}.tmp.$$"
trap 'rm -f "$TMP_P12"' EXIT

openssl pkcs12 -export \
  -in "${LIVE_DIR}/fullchain.pem" \
  -inkey "${LIVE_DIR}/privkey.pem" \
  -out "$TMP_P12" \
  -name "tesdeck" \
  -passout "env:P12_PASSWORD"

chmod 0640 "$TMP_P12"
mv -f "$TMP_P12" "$OUT_P12"

EXPIRES="$(openssl x509 -in "${LIVE_DIR}/fullchain.pem" -noout -enddate | cut -d= -f2)"
echo "[tesdeck] Exported PKCS#12 for ${DOMAIN} -> ${OUT_P12} (expires: ${EXPIRES})"
