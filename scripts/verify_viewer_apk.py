#!/usr/bin/env python3
"""Verify viewer APK integrity, startup class definitions and manifest boundary."""
from __future__ import annotations

import pathlib
import struct
import sys
import zipfile


def _uleb128(data: bytes, offset: int) -> int:
    """Return the offset immediately after a DEX ULEB128 value."""
    for i in range(5):
        value = data[offset + i]
        if value & 0x80 == 0:
            return offset + i + 1
    raise ValueError("invalid DEX ULEB128")


def defined_classes(data: bytes) -> set[str]:
    """Read class_def descriptors, not merely string/type references in DEX."""
    if not data.startswith(b"dex\n"):
        raise ValueError("invalid DEX magic")
    type_ids_size, type_ids_off = struct.unpack_from("<II", data, 0x40)
    class_defs_size, class_defs_off = struct.unpack_from("<II", data, 0x60)
    result: set[str] = set()
    for i in range(class_defs_size):
        class_idx = struct.unpack_from("<I", data, class_defs_off + i * 32)[0]
        if class_idx >= type_ids_size:
            raise ValueError("invalid DEX class type index")
        descriptor_idx = struct.unpack_from("<I", data, type_ids_off + class_idx * 4)[0]
        string_off = struct.unpack_from("<I", data, struct.unpack_from("<I", data, 0x3C)[0] + descriptor_idx * 4)[0]
        start = _uleb128(data, string_off)
        end = data.index(0, start)
        result.add(data[start:end].decode("ascii"))
    return result


if len(sys.argv) != 2:
    raise SystemExit("usage: verify_viewer_apk.py <apk>")
apk = pathlib.Path(sys.argv[1])
if not apk.is_file():
    raise SystemExit(f"APK not found: {apk}")

errors: list[str] = []
with zipfile.ZipFile(apk) as zf:
    bad_zip = zf.testzip()
    if bad_zip:
        raise SystemExit(f"corrupt APK entry: {bad_zip}")
    names = zf.namelist()
    dex_names = sorted(n for n in names if n.startswith("classes") and n.endswith(".dex"))
    native = [n for n in names if n.startswith("lib/")]
    if not dex_names:
        errors.append("no DEX files")
        defined: set[str] = set()
    else:
        try:
            defined = set().union(*(defined_classes(zf.read(n)) for n in dex_names))
        except (ValueError, IndexError, struct.error) as exc:
            errors.append(f"DEX class_def parse failed: {exc}")
            defined = set()
    manifest = zf.read("AndroidManifest.xml")

if any("onnxruntime" in n.lower() for n in names):
    errors.append("ONNX runtime found in viewer APK")

# vc429 emergency build intentionally runs without R8, so dormant bytecode can
# remain as in working vc427. The enforceable viewer boundary is the runtime
# manifest plus Platform.serverViewerMode; do not mistake inert DEX for a service.
for component in (
    b"com.cryptobot.app.service.TradingService",
    b"com.cryptobot.app.service.BootReceiver",
    b"com.cryptobot.app.headless.HeadlessMain",
    b"androidx.work.impl.WorkManagerInitializer",
):
    if component in manifest:
        errors.append(f"forbidden Android runtime component: {component.decode()}")

# Raw substring checks are insufficient: references can survive after shrinking
# removes the corresponding class_def. vc428 lacked Platform and PrefsAndroid.
for required in (
    "Lcom/cryptobot/app/CryptoBotApp;",
    "Lcom/cryptobot/app/MainActivity;",
    "Lcom/cryptobot/app/Platform;",
    "Lcom/cryptobot/app/data/PrefsAndroid;",
    "Lcom/cryptobot/app/remote/RemotePanel;",
    "Lcom/cryptobot/app/ui/RemoteAlgoTradingScreenKt;",
    "Lcom/cryptobot/app/engine/Ihg3Manager;",
    "Lcom/cryptobot/app/engine/ActaBotManager;",
):
    if required not in defined:
        errors.append(f"required viewer class definition missing: {required}")

if errors:
    raise SystemExit("VIEWER_APK_FAIL\n" + "\n".join(errors))
print(
    "VIEWER_APK_OK: "
    f"bytes={apk.stat().st_size}, dex_files={len(dex_names)}, "
    f"defined_classes={len(defined)}, native_files={len(native)}, "
    "startup_class_defs=ok, manifest_viewer=ok, onnx=absent"
)
