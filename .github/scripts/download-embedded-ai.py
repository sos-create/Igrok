#!/usr/bin/env python3
"""Fetch pinned embedded Igrok model/runtime assets and verify their SHA-256."""
from __future__ import annotations

import hashlib
import shutil
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
RESOURCES = ROOT / "src" / "main" / "resources" / "embedded-ai"

ASSETS = (
    (
        "https://huggingface.co/dikiyplayerpig/dpp-gpt-V2.15-Pro-260m/resolve/main/"
        "dpp-gptV2.15-pro-260m-Q3_K_M.gguf",
        RESOURCES / "model" / "dpp-gptV2.15-pro-260m-Q3_K_M.gguf",
        "291b93df763c850884639ce8a20370f67ccbedc2b9c5ab0109acf00d03b0b445",
    ),
    (
        "https://github.com/ggml-org/llama.cpp/releases/download/b12835/"
        "llama-b12835-bin-ubuntu-x64.tar.gz",
        RESOURCES / "runtime" / "llama-linux-x64.tar.gz",
        "8837fe8133ed9da785b83d694ebec67cee71bb7ccbfb507440c70d5694b6eff1",
    ),
    (
        "https://github.com/ggml-org/llama.cpp/releases/download/b12835/"
        "llama-b12835-bin-win-cpu-x64.zip",
        RESOURCES / "runtime" / "llama-windows-x64.zip",
        "be1493ce6ea53672105edf5a821ea2dc7c812a8e596e1aa31347313699afb3e7",
    ),
)


def digest(path: Path) -> str:
    hasher = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            hasher.update(chunk)
    return hasher.hexdigest()


def download(url: str, destination: Path, expected_sha256: str) -> None:
    destination.parent.mkdir(parents=True, exist_ok=True)
    if destination.is_file() and digest(destination) == expected_sha256:
        print(f"Verified cached asset: {destination.name}")
        return

    partial = destination.with_suffix(destination.suffix + ".part")
    partial.unlink(missing_ok=True)
    request = urllib.request.Request(
        url,
        headers={
            "User-Agent": "Igrok-Embedded-AI-Build/1.0",
            "Accept": "application/octet-stream",
        },
    )
    last_error: Exception | None = None
    for attempt in range(1, 4):
        try:
            print(f"Downloading {destination.name} (attempt {attempt}/3)...", flush=True)
            with urllib.request.urlopen(request, timeout=240) as response, partial.open("wb") as output:
                shutil.copyfileobj(response, output, length=1024 * 1024)
            actual = digest(partial)
            if actual != expected_sha256:
                raise RuntimeError(
                    f"SHA-256 mismatch for {destination.name}: expected {expected_sha256}, got {actual}"
                )
            partial.replace(destination)
            print(f"Verified {destination.name}: {destination.stat().st_size:,} bytes", flush=True)
            return
        except Exception as error:  # retry temporary CDN/network failures
            last_error = error
            partial.unlink(missing_ok=True)
            if attempt < 3:
                time.sleep(attempt * 3)
    raise RuntimeError(f"Could not fetch {destination.name}: {last_error}") from last_error


def download_license(url: str, destination: Path, required_text: str) -> None:
    destination.parent.mkdir(parents=True, exist_ok=True)
    if destination.is_file() and required_text in destination.read_text("utf-8", errors="ignore"):
        return
    request = urllib.request.Request(
        url, headers={"User-Agent": "Igrok-Embedded-AI-Build/1.0"}
    )
    with urllib.request.urlopen(request, timeout=60) as response:
        text = response.read().decode("utf-8")
    if required_text not in text:
        raise RuntimeError(f"Unexpected license content from {url}")
    destination.write_text(text, encoding="utf-8", newline="\n")


def main() -> int:
    for url, destination, checksum in ASSETS:
        download(url, destination, checksum)

    licenses = RESOURCES / "licenses"
    download_license(
        "https://www.apache.org/licenses/LICENSE-2.0.txt",
        licenses / "APACHE-LICENSE-2.0.txt",
        "Apache License",
    )
    download_license(
        "https://raw.githubusercontent.com/ggml-org/llama.cpp/b12835/LICENSE",
        licenses / "LLAMA-CPP-MIT-LICENSE.txt",
        "MIT License",
    )
    notice = """Third-party components bundled in the Igrok plugin

1. dpp-gpt V2.15 Pro 260M, Q3_K_M GGUF
   Author/project: dikiyplayerpig
   Source: https://huggingface.co/dikiyplayerpig/dpp-gpt-V2.15-Pro-260m
   Model license: Apache License 2.0 (see APACHE-LICENSE-2.0.txt)
   Model file SHA-256: 291b93df763c850884639ce8a20370f67ccbedc2b9c5ab0109acf00d03b0b445

2. llama.cpp CPU runtime, release b12835
   Project: ggml-org/llama.cpp
   Source: https://github.com/ggml-org/llama.cpp/releases/tag/b12835
   Runtime license: MIT (see LLAMA-CPP-MIT-LICENSE.txt)
   Linux archive SHA-256: 8837fe8133ed9da785b83d694ebec67cee71bb7ccbfb507440c70d5694b6eff1
   Windows archive SHA-256: be1493ce6ea53672105edf5a821ea2dc7c812a8e596e1aa31347313699afb3e7

The model weights and native runtime are third-party components. Igrok source
code remains separately licensed by its repository. No external AI service is
required at runtime.
"""
    (licenses / "THIRD-PARTY-NOTICES.txt").write_text(notice, encoding="utf-8", newline="\n")
    total = sum(destination.stat().st_size for _, destination, _ in ASSETS)
    print(f"Embedded model + CPU runtimes: {total:,} bytes")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as error:
        print(f"ERROR: {error}", file=sys.stderr)
        raise SystemExit(1)
