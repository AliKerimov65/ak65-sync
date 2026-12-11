#!/usr/bin/env python3
"""Fail when R8 breaks names hard-coded in the packaged ONNX Runtime JNI library."""

import re
import struct
import sys
import zipfile
from pathlib import Path

JNI_CLASS = re.compile(rb"ai/onnxruntime/[A-Za-z0-9_$]+")
REQUIRED_FIELDS = {
    "ai.onnxruntime.TensorInfo": ("shape", "type", "onnxType", "numElements"),
    "ai.onnxruntime.TensorInfo$OnnxTensorType": ("value",),
    "ai.onnxruntime.OnnxJavaType": ("value",),
}


def fail(errors):
    for error in errors:
        print("ONNX_JNI_RELEASE_ERROR:", error, file=sys.stderr)
    return 1


def read_uleb128(data, offset):
    value = 0
    for shift in range(0, 35, 7):
        byte = data[offset]
        offset += 1
        value |= (byte & 0x7F) << shift
        if byte < 0x80:
            return value, offset
    raise ValueError("invalid DEX ULEB128 value")


def read_dex_fields(data):
    """Return (class descriptor, field name) pairs from one DEX file."""
    if not data.startswith(b"dex\n"):
        raise ValueError("invalid DEX header")
    string_count, string_offset = struct.unpack_from("<II", data, 56)
    type_count, type_offset = struct.unpack_from("<II", data, 64)
    field_count, field_offset = struct.unpack_from("<II", data, 80)
    strings = []
    for index in range(string_count):
        item_offset = struct.unpack_from("<I", data, string_offset + index * 4)[0]
        _, text_offset = read_uleb128(data, item_offset)
        text_end = data.index(0, text_offset)
        text = data[text_offset:text_end].replace(b"\xC0\x80", b"\x00")
        strings.append(text.decode("utf-8", errors="surrogatepass"))
    types = [
        strings[struct.unpack_from("<I", data, type_offset + index * 4)[0]]
        for index in range(type_count)
    ]
    fields = set()
    for index in range(field_count):
        class_index, _, name_index = struct.unpack_from(
            "<HHI", data, field_offset + index * 8,
        )
        fields.add((types[class_index], strings[name_index]))
    return fields


def main(apk_path, mapping_path):
    apk = Path(apk_path)
    mapping_file = Path(mapping_path)
    with zipfile.ZipFile(apk) as package:
        so_names = [
            name for name in package.namelist()
            if name.endswith("/libonnxruntime4j_jni.so")
        ]
        if not so_names:
            return fail(["libonnxruntime4j_jni.so is absent from APK"])
        native = package.read(sorted(so_names)[0])
        dex_names = sorted(
            name for name in package.namelist()
            if re.fullmatch(r"classes(?:\d+)?\.dex", name)
        )
        if not dex_names:
            return fail(["DEX files are absent from APK"])
        available_fields = set()
        for dex_name in dex_names:
            available_fields.update(read_dex_fields(package.read(dex_name)))
    classes = sorted({
        match.group().decode("ascii").replace("/", ".")
        for match in JNI_CLASS.finditer(native)
    })
    if "ai.onnxruntime.TensorInfo" not in classes:
        return fail(["TensorInfo JNI reference was not detected; verifier needs review"])

    mapping = mapping_file.read_text(encoding="utf-8")
    errors = []
    for name in classes:
        match = re.search(rf"(?m)^{re.escape(name)} -> ([^:]+):$", mapping)
        if match is None:
            errors.append(f"{name}: class shrunk from release DEX")
        elif match.group(1) != name:
            errors.append(f"{name}: renamed to {match.group(1)}, JNI expects original name")

    # R8 omits unchanged fields from mapping.txt. Verify their actual names in DEX.
    for name, fields in REQUIRED_FIELDS.items():
        descriptor = "L" + name.replace(".", "/") + ";"
        for field in fields:
            if (descriptor, field) not in available_fields:
                errors.append(f"{name}.{field}: field renamed or removed, JNI expects original name")

    if errors:
        return fail(errors)
    print(f"ONNX_JNI_RELEASE_OK: {len(classes)} JNI classes and required fields preserved in {apk.name}")
    return 0


if __name__ == "__main__":
    if len(sys.argv) != 3:
        print("usage: verify_onnx_jni_release.py APP.apk mapping.txt", file=sys.stderr)
        sys.exit(2)
    sys.exit(main(sys.argv[1], sys.argv[2]))
