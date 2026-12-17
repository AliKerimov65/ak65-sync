#!/usr/bin/env python3
"""Fail CI if Android APK contains server execution or dead heavyweight code."""
from __future__ import annotations

import pathlib
import sys
import zipfile

if len(sys.argv) != 2:
    raise SystemExit("usage: verify_viewer_apk.py <apk>")
apk = pathlib.Path(sys.argv[1])
if not apk.is_file():
    raise SystemExit(f"APK not found: {apk}")

with zipfile.ZipFile(apk) as zf:
    bad_zip = zf.testzip()
    if bad_zip:
        raise SystemExit(f"corrupt APK entry: {bad_zip}")
    names = zf.namelist()
    dex_names = sorted(n for n in names if n.startswith("classes") and n.endswith(".dex"))
    dex = b"".join(zf.read(n) for n in dex_names)
    native = [n for n in names if n.startswith("lib/")]

errors: list[str] = []
if any("onnxruntime" in n.lower() for n in names):
    errors.append("ONNX runtime found in viewer APK")
for descriptor in (
    b"Lai/onnxruntime/",
    b"Lcom/cryptobot/app/headless/",
    b"Lcom/cryptobot/app/capsule/",
    b"Lcom/cryptobot/app/service/TradingService;",
    b"Lcom/cryptobot/app/engine/ScannerOrderEngine;",
    # R8 может оставить пустую оболочку TrajectoryTracker после удаления
    # server-only hook'ов. Рабочая телеметрия неотделима от nested-классов
    # и потока; их возврат в viewer запрещён.
    b"Lcom/cryptobot/app/engine/TrajectoryTracker$",
    b"trajectory-tracker",
    b"Lcom/cryptobot/app/engine/PositionAdvisor;",
    b"Lcom/cryptobot/app/engine/AdvisorPowers;",
    b"Lcom/cryptobot/app/ui/TransferToServerCardKt;",
):
    if descriptor in dex:
        errors.append(f"forbidden DEX descriptor: {descriptor.decode()}")
for required in (
    b"Lcom/cryptobot/app/CryptoBotApp;",
    b"Lcom/cryptobot/app/MainActivity;",
    b"Lcom/cryptobot/app/remote/RemotePanel;",
    b"Lcom/cryptobot/app/ui/RemoteAlgoTradingScreenKt;",
    b"Lcom/cryptobot/app/engine/Ihg3Manager;",
    b"Lcom/cryptobot/app/engine/ActaBotManager;",
):
    if required not in dex:
        errors.append(f"required viewer descriptor missing: {required.decode()}")
if not dex_names:
    errors.append("no DEX files")

if errors:
    raise SystemExit("VIEWER_APK_FAIL\n" + "\n".join(errors))
print(
    "VIEWER_APK_OK: "
    f"bytes={apk.stat().st_size}, dex_files={len(dex_names)}, "
    f"dex_uncompressed={len(dex)}, native_files={len(native)}, onnx=absent, "
    "headless=absent, capsules=absent, phone_service=absent"
)
