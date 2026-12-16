#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Read IPSW manifest metadata without extracting or installing firmware."""
import argparse
import json
import plistlib
import zipfile

MAX_MANIFEST = 16 * 1024 * 1024
KNOWN_PHONE = "iPhone14,7"
KNOWN_BUILD = "24B156"
KNOWN_VERSION = "27.2.1"


def inspect(path):
    with zipfile.ZipFile(path) as archive:
        manifests = [entry for entry in archive.infolist()
                     if entry.filename == "BuildManifest.plist"]
        if len(manifests) != 1:
            raise ValueError("Expected exactly one BuildManifest.plist")
        entry = manifests[0]
        if entry.file_size > MAX_MANIFEST:
            raise ValueError("BuildManifest.plist is too large")
        with archive.open(entry) as stream:
            raw = stream.read(MAX_MANIFEST + 1)
        if len(raw) > MAX_MANIFEST:
            raise ValueError("BuildManifest.plist is too large")
        manifest = plistlib.loads(raw)
        if not isinstance(manifest, dict):
            raise ValueError("Invalid manifest")
        version = manifest.get("ProductVersion")
        build = manifest.get("ProductBuildVersion")
        products = manifest.get("SupportedProductTypes")
        if not isinstance(version, str) or not isinstance(build, str):
            raise ValueError("Missing version or build")
        if not isinstance(products, list) or not all(isinstance(p, str) for p in products):
            raise ValueError("Missing supported product types")
        known = (KNOWN_PHONE in products and version == KNOWN_VERSION
                 and build == KNOWN_BUILD)
        return {
            "version": version,
            "build": build,
            "products": products,
            "known_phone_profile": known,
            "note": "Metadata only; not proof of archive integrity or boot compatibility.",
        }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("ipsw")
    args = parser.parse_args()
    try:
        report = inspect(args.ipsw)
    except (OSError, ValueError, zipfile.BadZipFile, plistlib.InvalidFileException) as exc:
        parser.exit(2, f"Invalid IPSW: {exc}\n")
    print(json.dumps(report, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
