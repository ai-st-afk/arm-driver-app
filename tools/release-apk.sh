#!/bin/bash
# Сборка и публикация новой версии приложения для самообновления телефонов.
#
#   tools/release-apk.sh              — собрать, подписать и выложить на шлюз
#   tools/release-apk.sh --no-upload  — только собрать и подписать (проверка)
#
# Выкладка: ARM_DRIVER_SERVER=admin-ai@192.168.26.163 (внутренний адрес srv-ai)
# из офиса напрямую, из дома через L2TP VPN; см. AGENTS.md.
# Не использовать публичный HTTPS-домен как SSH-адрес.
# Необязательно:
# ARM_DRIVER_SSH_PASS_FILE=файл-с-паролем (если вход по паролю, нужен sshpass).
# По умолчанию APK и latest.json кладутся в ~/apps/arm-driver-app/releases-isolated.
# Для боевого шлюза задайте ARM_DRIVER_REMOTE_RELEASES_DIR=apps/arm-driver-app/releases-prod,
# ARM_DRIVER_GATEWAY_BASE_URL=https://arm-driver.profstroy-services.ru/prod/,
# ARM_DRIVER_MOBILE_TOKEN_FILE=путь-к-файлу-с-мобильным-токеном и
# ARM_DRIVER_BUILD_TARGET=prod. Для test3: ARM_DRIVER_BUILD_TARGET=test3,
# корневой шлюз / и каталог releases-isolated.
# ARM_DRIVER_MIN_SUPPORTED_VERSION_CODE=код версии, ниже которой следующий рейс
# недоступен до установки APK; по умолчанию 0 (обычное обновление).
#
# Подпись — ключами из ~/.arm-driver. У test3 отдельные test3.jks и test3.pass.
# Без этой папки опубликовать обновление,
# которое встанет поверх уже установленного приложения, невозможно —
# её резервная копия хранится отдельно от этого Mac.
set -euo pipefail

UPLOAD=1
[ "${1:-}" = "--no-upload" ] && UPLOAD=0

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
KEYS="$HOME/.arm-driver"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$(ls -d "$SDK"/build-tools/*/ | sort -V | tail -1)"
REMOTE_DIR="${ARM_DRIVER_REMOTE_RELEASES_DIR:-apps/arm-driver-app/releases-isolated}"
case "$REMOTE_DIR" in
  apps/arm-driver-app/releases-isolated) DEFAULT_TARGET=test3 ;;
  apps/arm-driver-app/releases-prod) DEFAULT_TARGET=prod ;;
  *) DEFAULT_TARGET=unknown ;;
esac
BUILD_TARGET="${ARM_DRIVER_BUILD_TARGET:-$DEFAULT_TARGET}"
case "$BUILD_TARGET" in
  prod|test3) ;;
  *) echo "неизвестный контур сборки" >&2; exit 1 ;;
esac
OUT="$ROOT/android/app/build/publish/$BUILD_TARGET"

if [ "$UPLOAD" = 1 ]; then
  case "$REMOTE_DIR:$BUILD_TARGET" in
    apps/arm-driver-app/releases-isolated:test3|apps/arm-driver-app/releases-prod:prod) ;;
    *) echo "несоответствие сборки $BUILD_TARGET и каталога $REMOTE_DIR" >&2; exit 1 ;;
  esac
fi
if [ "$BUILD_TARGET" != prod ] && [ "${ARM_DRIVER_GATEWAY_BASE_URL:-https://arm-driver.profstroy-services.ru/}" != "https://arm-driver.profstroy-services.ru/" ]; then
  echo "тестовая сборка должна использовать тестовый шлюз /" >&2
  exit 1
fi
if [ "$BUILD_TARGET" = prod ] && [ "${ARM_DRIVER_GATEWAY_BASE_URL:-}" != "https://arm-driver.profstroy-services.ru/prod/" ] && [ "$UPLOAD" = 1 ]; then
  echo "боевая сборка должна использовать шлюз /prod/" >&2
  exit 1
fi
export ARM_DRIVER_BUILD_TARGET="$BUILD_TARGET"
if [ "$BUILD_TARGET" = test3 ] && [ "$UPLOAD" = 1 ]; then
  python3 - "$ROOT/android/app/google-services.json" <<'PY'
import json
import sys
from pathlib import Path

config = Path(sys.argv[1])
if not config.is_file() or not any(
    app["client_info"]["android_client_info"]["package_name"] == "ru.profstroyservices.armdriver.test3"
    for app in json.loads(config.read_text())["client"]
):
    raise SystemExit("Для отдельного тестового приложения нужен клиент ru.profstroyservices.armdriver.test3 в Firebase.")
PY
fi

if [ -n "${ARM_DRIVER_MOBILE_TOKEN_FILE:-}" ]; then
  [ -f "$ARM_DRIVER_MOBILE_TOKEN_FILE" ] || { echo "нет файла мобильного токена" >&2; exit 1; }
  export ARM_DRIVER_GATEWAY_MOBILE_TOKEN="$(cat "$ARM_DRIVER_MOBILE_TOKEN_FILE")"
fi

if [ "$BUILD_TARGET" = prod ]; then
  REQUIRED_KEYS=(release.jks release.pass debug.keystore signing.lineage)
else
  REQUIRED_KEYS=(test3.jks test3.pass signing.lineage)
fi
for f in "${REQUIRED_KEYS[@]}"; do
  [ -f "$KEYS/$f" ] || { echo "нет $KEYS/$f — подписать обновление нечем" >&2; exit 1; }
done

GRADLE="${GRADLE:-$(command -v gradle || ls "$HOME"/.gradle/wrapper/dists/gradle-8.9-bin/*/gradle-8.9/bin/gradle | head -1)}"
ARM_DRIVER_ISOLATED_BUILD_DIR="$(mktemp -d "${TMPDIR:-/tmp}/arm-driver-release-$BUILD_TARGET.XXXXXX")"
export ARM_DRIVER_ISOLATED_BUILD_DIR
trap 'rm -rf "$ARM_DRIVER_ISOLATED_BUILD_DIR"' EXIT
(cd "$ROOT/android" && "$GRADLE" :app:assembleRelease --no-build-cache --no-configuration-cache \
  --project-cache-dir "$ARM_DRIVER_ISOLATED_BUILD_DIR/project-cache" \
  -Pkotlin.incremental=false -Pkotlin.compiler.execution.strategy=in-process -q)

rm -rf "$OUT" && mkdir -p "$OUT"
"$BT"zipalign -p -f 4 "$ARM_DRIVER_ISOLATED_BUILD_DIR/outputs/apk/release/app-release-unsigned.apk" "$OUT/aligned.apk"

if [ "$BUILD_TARGET" = prod ]; then
  # Старый и действующий боевые ключи сохраняют совместимость обновлений.
  "$BT"apksigner sign \
    --ks "$KEYS/debug.keystore" --ks-key-alias androiddebugkey --ks-pass pass:android \
    --next-signer --ks "$KEYS/release.jks" --ks-key-alias armdriver --ks-pass file:"$KEYS/release.pass" \
    --lineage "$KEYS/signing.lineage" \
    --out "$OUT/signed.apk" "$OUT/aligned.apk"
else
  "$BT"apksigner sign \
    --ks "$KEYS/test3.jks" --ks-key-alias armdriver-test3 --ks-pass file:"$KEYS/test3.pass" \
    --out "$OUT/signed.apk" "$OUT/aligned.apk"
  # Сравниваем сертификаты, а не имена файлов и псевдонимы ключей.
  signer_digests() {
    "$BT"apksigner verify --print-certs "$1" | awk '/certificate SHA-256 digest:/ {print $NF}'
  }
  PROD_SIGNERS="$("$BT"apksigner lineage --in "$KEYS/signing.lineage" --print-certs | awk '/certificate SHA-256 digest:/ {print $NF}')"
  TEST_SIGNERS="$(signer_digests "$OUT/signed.apk")"
  if [ -z "$PROD_SIGNERS" ] || [ -z "$TEST_SIGNERS" ] || grep -Fxf <(printf '%s\n' "$PROD_SIGNERS") <<<"$TEST_SIGNERS"; then
    echo "ключ подписи test3 должен отличаться от всей боевой цепочки" >&2
    exit 1
  fi
fi
"$BT"apksigner verify "$OUT/signed.apk"

BADGING="$("$BT"aapt2 dump badging "$OUT/signed.apk")"
BADGING="${BADGING%%$'\n'*}"
VERSION_CODE="$(sed -E "s/.*versionCode='([0-9]+)'.*/\1/" <<<"$BADGING")"
VERSION_NAME="$(sed -E "s/.*versionName='([^']+)'.*/\1/" <<<"$BADGING")"
PACKAGE_ID="$(sed -E "s/^package: name='([^']+)'.*/\1/" <<<"$BADGING")"
python3 "$ROOT/tools/python/verify_apk_channel.py" "$OUT/signed.apk" "$BUILD_TARGET" "$VERSION_NAME" "$PACKAGE_ID"
APK="arm-driver-$VERSION_NAME.apk"
mv "$OUT/signed.apk" "$OUT/$APK"
rm -f "$OUT/aligned.apk" "$OUT/signed.apk.idsig"

SHA256="$(shasum -a 256 "$OUT/$APK" | cut -d' ' -f1)"
SIZE="$(stat -f%z "$OUT/$APK")"
MIN_SUPPORTED_VERSION_CODE="${ARM_DRIVER_MIN_SUPPORTED_VERSION_CODE:-0}"
if [[ ! "$MIN_SUPPORTED_VERSION_CODE" =~ ^[0-9]+$ ]] || (( MIN_SUPPORTED_VERSION_CODE > VERSION_CODE )); then
  echo "неверный ARM_DRIVER_MIN_SUPPORTED_VERSION_CODE: ожидается число от 0 до $VERSION_CODE" >&2
  exit 1
fi
cat >"$OUT/latest.json" <<EOF
{"version_code":$VERSION_CODE,"version_name":"$VERSION_NAME","min_supported_version_code":$MIN_SUPPORTED_VERSION_CODE,"file":"$APK","sha256":"$SHA256","size":$SIZE}
EOF

echo "собрано: $OUT/$APK ($VERSION_NAME, код $VERSION_CODE, $((SIZE / 1024 / 1024)) МБ)"

[ "$UPLOAD" = 1 ] || exit 0
: "${ARM_DRIVER_SERVER:?укажите ARM_DRIVER_SERVER=user@host}"

SSH=(ssh)
SCP=(scp -O -q)
# Отдельный ключ этого проекта, если он не загружен в ssh-agent.
if [ -n "${ARM_DRIVER_SSH_KEY_FILE:-}" ]; then
  SSH+=( -i "$ARM_DRIVER_SSH_KEY_FILE" )
  SCP+=( -i "$ARM_DRIVER_SSH_KEY_FILE" )
fi
if [ -n "${ARM_DRIVER_SSH_INTERFACE:-}" ]; then
  SSH+=( -o "BindInterface=$ARM_DRIVER_SSH_INTERFACE" )
  SCP+=( -o "BindInterface=$ARM_DRIVER_SSH_INTERFACE" )
fi
# scp, не rsync: под sshpass rsync падает на setpgid.
if [ -n "${ARM_DRIVER_SSH_PASS_FILE:-}" ]; then
  SSH=(sshpass -f "$ARM_DRIVER_SSH_PASS_FILE" ssh)
  SCP=(sshpass -f "$ARM_DRIVER_SSH_PASS_FILE" scp -O -q)
fi
if [ -n "${ARM_DRIVER_SSH_PROXY_COMMAND:-}" ]; then
  SSH+=( -o "ProxyCommand=$ARM_DRIVER_SSH_PROXY_COMMAND" )
  SCP+=( -o "ProxyCommand=$ARM_DRIVER_SSH_PROXY_COMMAND" )
fi

"${SSH[@]}" "$ARM_DRIVER_SERVER" "mkdir -p ~/$REMOTE_DIR"
"${SCP[@]}" "$OUT/$APK" "$ARM_DRIVER_SERVER:$REMOTE_DIR/.$APK.tmp"
"${SCP[@]}" "$OUT/latest.json" "$ARM_DRIVER_SERVER:$REMOTE_DIR/.latest.json.tmp"
# Залитое под временными именами подменяется переименованием — атомарно.
# Сначала файл, потом манифест: телефон не должен увидеть версию раньше,
# чем её можно скачать. Старые APK остаются для отката.
"${SSH[@]}" "$ARM_DRIVER_SERVER" "cd ~/$REMOTE_DIR && chmod 644 .$APK.tmp .latest.json.tmp \
  && mv .$APK.tmp $APK && mv .latest.json.tmp latest.json"
# Тот же файл — для ручной установки на новый телефон.
mkdir -p "$HOME/Desktop/arm-driver-apk"
cp "$OUT/$APK" "$HOME/Desktop/arm-driver-apk/arm-driver-${BUILD_TARGET}-v$VERSION_NAME.apk"
echo "опубликовано: $VERSION_NAME — телефоны заберут при следующем открытии приложения"
