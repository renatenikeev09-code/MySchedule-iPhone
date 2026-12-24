#!/usr/bin/env python3
"""Same-length DEX string patch for the original MySchedule Android APK.

The J5 domain is accessed through the existing public HTTPS tunnel on port 443.
The explicit :000443 spelling preserves the 40-byte DEX string length while
java.net.URL normalizes the port to 443. Only the six embedded Supabase URLs
are changed; layouts, resources, package name and application logic are intact.
"""
from __future__ import annotations
import argparse, hashlib, struct, zipfile, zlib
from pathlib import Path

OLD = b"https://hpxjnzdhybdqjqwmmcmn.supabase.co"
NEW = b"https://myschedule-j5.duckdns.org:000443"

def patch_dex(data: bytes, entry: str):
    count = data.count(OLD)
    if count:
        if len(OLD) != len(NEW):
            raise ValueError("Replacement must preserve the DEX string length")
        data = data.replace(OLD, NEW)
        if data[:4] != b"dex\n" or len(data) < 112:
            raise ValueError(f"Invalid DEX header: {entry}")
        data = data[:12] + hashlib.sha1(data[32:]).digest() + data[32:]
        data = data[:8] + struct.pack("<I", zlib.adler32(data[12:]) & 0xffffffff) + data[12:]
    return data, count

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("input", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    if not args.input.is_file():
        raise SystemExit("Original APK not found")
    changed = {}
    total = 0
    with zipfile.ZipFile(args.input, "r") as src, zipfile.ZipFile(args.output, "w") as dst:
        dst.comment = src.comment
        names = src.namelist()
        if len(names) != len(set(names)):
            raise SystemExit("APK contains duplicate ZIP entries; refusing to rewrite")
        for info in src.infolist():
            name = info.filename
            # The original APK signature cannot survive a changed DEX; the output
            # must be signed with a new key after this script finishes.
            if name.upper().startswith("META-INF/") and name.upper().endswith((".RSA", ".DSA", ".EC", ".SF")):
                continue
            payload = src.read(name)
            if name.startswith("classes") and name.endswith(".dex"):
                payload, count = patch_dex(payload, name)
                if count:
                    changed[name] = count
                    total += count
            dst.writestr(info, payload)
    if total == 0:
        args.output.unlink(missing_ok=True)
        raise SystemExit("No Supabase endpoint strings were found")
    with zipfile.ZipFile(args.output, "r") as check:
        for name, count in changed.items():
            data = check.read(name)
            if OLD in data or data.count(NEW) != count:
                raise SystemExit(f"URL replacement verification failed: {name}")
            if struct.unpack("<I", data[8:12])[0] != (zlib.adler32(data[12:]) & 0xffffffff):
                raise SystemExit(f"DEX Adler-32 mismatch: {name}")
            if data[12:32] != hashlib.sha1(data[32:]).digest():
                raise SystemExit(f"DEX SHA-1 mismatch: {name}")
    print({"ok": True, "changed_dex": changed, "total_replacements": total,
           "new_base": NEW.decode(), "same_length": len(OLD) == len(NEW)})

if __name__ == "__main__":
    main()
