#!/bin/bash
# Toolchain bootstrap: Android cmdline-tools + Gradle 8.9 + JDK (msopenjdk-17)
set -x
mkdir -p /tmp/android-sdk/cmdline-tools /tmp/dl
cd /tmp/dl

# --- JDK with jlink (system java-17-openjdk is JRE-only) ---
if [ ! -x /usr/lib/jvm/msopenjdk-17-amd64/bin/jlink ]; then
  for i in 1 2 3; do apt-get update -q && break || sleep 5; done
  for i in 1 2 3; do apt-get install -y -q msopenjdk-17 && break || { apt-get update -q; sleep 5; }; done
fi

# --- Android cmdline-tools ---
if [ ! -x /tmp/android-sdk/cmdline-tools/latest/bin/sdkmanager ]; then
  for i in 1 2 3 4; do
    curl -sSL -o cmdtools.zip https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip && break
    sleep 5
  done
  unzip -q -o cmdtools.zip -d /tmp/android-sdk/cmdline-tools
  mkdir -p /tmp/android-sdk/cmdline-tools/latest
  mv /tmp/android-sdk/cmdline-tools/cmdline-tools/* /tmp/android-sdk/cmdline-tools/latest/
fi

# --- SDK packages ---
export ANDROID_HOME=/tmp/android-sdk
yes | /tmp/android-sdk/cmdline-tools/latest/bin/sdkmanager --licenses >/dev/null 2>&1
for i in 1 2 3; do
  /tmp/android-sdk/cmdline-tools/latest/bin/sdkmanager "platforms;android-34" "build-tools;34.0.0" && break
  sleep 5
done

# --- Gradle 8.9 ---
if [ ! -x /tmp/gradle-8.9/bin/gradle ]; then
  for i in 1 2 3 4; do
    curl -sSL -o gradle.zip https://services.gradle.org/distributions/gradle-8.9-bin.zip && break
    sleep 5
  done
  unzip -q -o gradle.zip -d /tmp
fi
echo SETUP_DONE
