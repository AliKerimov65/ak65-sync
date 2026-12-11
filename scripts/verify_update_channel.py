#!/usr/bin/env python3
"""Приёмка канала обновления перед публикацией и после неё.

Проверяет манифест, HTTPS и каждый APK/mirror. По умолчанию не скачивает APK
целиком; флаг --download дополнительно сверяет SHA-256 всех источников.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from urllib.error import HTTPError
from urllib.parse import urljoin, urlparse
from urllib.request import Request, urlopen

REDIRECTS = {301, 302, 303, 307, 308}
SHA256_RE = re.compile(r"^[0-9a-fA-F]{64}$")
HEADERS = {"User-Agent": "curl/8.0", "Accept-Encoding": "identity"}


def https(url: str) -> bool:
    try:
        p = urlparse(url)
        return p.scheme.lower() == "https" and bool(p.hostname)
    except Exception:
        return False


def open_https(start: str, timeout: int = 30, full: bool = False):
    current = start
    for _ in range(6):
        if not https(current):
            raise ValueError(f"Разрешён только HTTPS: {current}")
        headers = dict(HEADERS)
        if not full:
            headers["Range"] = "bytes=0-15"
        request = Request(current, headers=headers)
        try:
            response = urlopen(request, timeout=timeout)
        except HTTPError as exc:
            if exc.code not in REDIRECTS:
                raise
            response = exc
        status = response.status
        if status in REDIRECTS:
            location = response.headers.get("Location")
            response.close()
            if not location:
                raise ValueError(f"HTTP {status} без Location: {current}")
            current = urljoin(current, location)
            continue
        return current, response
    raise ValueError(f"Слишком много перенаправлений: {start}")


def probe(url: str, download: bool) -> dict:
    result = {"url": url, "ok": False}
    try:
        final_url, response = open_https(url, full=download)
        with response:
            result["finalUrl"] = final_url
            result["status"] = response.status
            result["contentType"] = response.headers.get("Content-Type", "")
            if download:
                digest = hashlib.sha256()
                size = 0
                while True:
                    chunk = response.read(1024 * 1024)
                    if not chunk:
                        break
                    digest.update(chunk)
                    size += len(chunk)
                result["size"] = size
                result["sha256"] = digest.hexdigest()
                first = b""
            else:
                first = response.read(16)
                result["headHex"] = first.hex()
            result["isHtml"] = first.lstrip().startswith(b"<")
            result["ok"] = response.status in (200, 206) and not result["isHtml"]
    except Exception as exc:
        result["error"] = f"{type(exc).__name__}: {exc}"
    return result


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("manifest", help="HTTPS URL version.json")
    parser.add_argument("--download", action="store_true", help="Скачать и сверить все APK")
    args = parser.parse_args()
    if not https(args.manifest):
        print("Манифест должен использовать HTTPS", file=sys.stderr)
        return 2
    try:
        _, response = open_https(args.manifest, full=True)
        with response:
            manifest = json.loads(response.read(2 * 1024 * 1024))
    except Exception as exc:
        print(f"Манифест недоступен: {type(exc).__name__}: {exc}", file=sys.stderr)
        return 2

    errors = []
    version = manifest.get("versionCode")
    if not isinstance(version, int) or version <= 0:
        errors.append("versionCode некорректен")
    sha = str(manifest.get("sha256", ""))
    if not SHA256_RE.fullmatch(sha):
        errors.append("sha256 обязателен и должен содержать 64 hex-символа")
    urls = [manifest.get("apkUrl", "")] + list(manifest.get("apkMirrors") or [])
    if not urls or any(not isinstance(url, str) or not https(url) for url in urls):
        errors.append("apkUrl и все apkMirrors должны быть HTTPS URL")

    report = {"versionCode": version, "versionName": manifest.get("versionName"), "errors": errors, "sources": []}
    if not errors:
        for url in urls:
            item = probe(url, args.download)
            if args.download and item.get("ok"):
                item["ok"] = item.get("sha256", "").lower() == sha.lower() and item.get("size", 0) >= 100_000
            report["sources"].append(item)
        failed = [item for item in report["sources"] if not item["ok"]]
        if len(failed) == len(report["sources"]):
            errors.append("Ни один источник APK не прошёл проверку")
        elif failed:
            errors.append("Не все опубликованные источники APK прошли проверку")
    report["errors"] = errors
    report["ok"] = not errors
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0 if report["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
