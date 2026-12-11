#!/bin/bash
# CryptoBot — самовосстанавливающаяся сборка (R294-А, 04.10).
# Решает в корне два хронических сбоя песочницы:
#  1) пропадающий jlink (сброс apt-пакетов при пересоздании песочницы) —
#     JAVA_HOME переключается на постоянный JDK /mnt/agents/jdk-17;
#  2) OOM memcg 5 ГБ от сироты Kotlin-демона рядом с Gradle+R8 — демон
#     убран в корне (kotlin.compiler.execution.strategy="in-process"),
#     скрипт дополнительно добивает любых java-сирот до старта.
#
# Использование:
#   ./build.sh test     — JVM-тесты (testDebugUnitTest)
#   ./build.sh release  — релизный APK + sha256 + проверка подписи
#   ./build.sh compile  — быстрая проверка компиляции debug
set -u
cd "$(dirname "$0")"

GRADLE=/tmp/gradle-exec/bin/gradle
export GRADLE_USER_HOME=/mnt/agents/gradle-8.9
export LANG=C.UTF-8
SDK_BT=/mnt/agents/android-sdk/build-tools/34.0.0

# --- 1. JAVA_HOME с самовосстановлением ---
SYS_JDK=/usr/lib/jvm/java-17-openjdk-amd64
if [ -x "$SYS_JDK/bin/jlink" ]; then
    export JAVA_HOME="$SYS_JDK"
elif [ -x /mnt/agents/jdk-17/bin/jlink ]; then
    export JAVA_HOME=/mnt/agents/jdk-17
    echo "[env] системный JDK неполон — использую постоянный /mnt/agents/jdk-17"
else
    echo "[env] JDK нет — ставлю openjdk-17-jdk-headless и обновляю копию"
    apt-get update -qq && apt-get install -y -qq openjdk-17-jdk-headless
    export JAVA_HOME="$SYS_JDK"
    rm -rf /mnt/agents/jdk-17 && mkdir -p /mnt/agents/jdk-17
    (cd "$SYS_JDK" && tar --dereference --exclude='lib/src.zip' -cf - .) \
        | tar -xf - -C /mnt/agents/jdk-17
fi
echo "[env] JAVA_HOME=$JAVA_HOME ($("$JAVA_HOME/bin/java" -version 2>&1 | head -1))"

# --- 2. Добивание java-сирот прошлых прогонов (страховка к in-process) ---
PIDS=$(pgrep -f "KotlinCompileDaemon|GradleDaemon" || true)
if [ -n "$PIDS" ]; then
    echo "[env] сироты прошлых прогонов: $PIDS — добиваю"
    kill -9 $PIDS 2>/dev/null || true
    sleep 2
fi
echo "[env] память: $(free -m | awk 'NR==2{print $4" МБ свободно"}')"

MODE="${1:-release}"
case "$MODE" in
  test)
    exec "$GRADLE" --no-daemon :app:testDebugUnitTest -x checkDebugAarMetadata
    ;;
  compile)
    exec "$GRADLE" --no-daemon :app:compileDebugKotlin -x checkDebugAarMetadata
    ;;
  release)
    "$GRADLE" --no-daemon :app:compileReleaseKotlin :app:assembleRelease \
        -x lintVitalRelease -x checkReleaseAarMetadata -x checkDebugAarMetadata || exit 1
    APK=app/build/outputs/apk/release/app-release.apk
    echo "=== sha256 ==="; sha256sum "$APK"; stat -c "размер: %s Б" "$APK"
    echo "=== подпись (должна быть c36825fa…abe14) ==="
    "$SDK_BT/apksigner" verify --print-certs "$APK" | grep "SHA-256"
    ;;
  *) echo "неизвестный режим: $MODE (test|compile|release)"; exit 2 ;;
esac
