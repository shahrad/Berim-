#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 the WayOut project
# Built-APK guard. Reads the APK itself, not the build files:
# badging must carry the code versionName, the Android 8
# (API 26) sdkVersion floor the code declares, the split
# versionCode for its ABI (base + 1 arm64-v8a, base + 2
# armeabi-v7a, PattNG's offsets), and exactly that one ABI's
# native code. The seed list and every bundled core library
# must be inside the APK for that ABI, each exactly once, and
# the seed asset itself must validate: at least 1000 distinct
# parseable configs and at most 16 MiB, the same road
# scripts/fetch-cores.sh runs before packaging (this script
# owns that validator; fetch-cores.sh calls it through
# --validate-seed so the two roads can never drift). With
# --release, the signing certificate SHA-256 fingerprint must
# also match the pin in scripts/pins.env, derived from the
# published signed APK, so a release signed with the wrong
# key fails before publishing.
#
# Every shipped native library must also load on that floor:
# its ELF Android note (.note.android.ident) must name an API
# at or below minSdk, so an API 29 core can never ride into
# an Android 8 APK again. The one named exception is the
# Zeptun core, which carries no Android note and no
# DT_NEEDED entry at all (its only undefined symbol is
# getauxval, present since long before API 26); a noteless
# library with any DT_NEEDED still fails.
#
# Usage: scripts/verify-apk.sh <apk> [--release]
#        scripts/verify-apk.sh --validate-seed <file>
#        scripts/verify-apk.sh --native-api <lib.so> [...]
# Needs aapt2 and apksigner from the Android SDK build-tools,
# found on PATH or under $ANDROID_HOME / $ANDROID_SDK_ROOT,
# plus unzip and python3 for the seed validation.
#
# Section map:
#   1. validate_seed(): the embedded-Python seed validator,
#      a rule-for-rule mirror of the app parser (mapped in
#      detail at the function). Defined first because both
#      entry roads use it.
#   2. --validate-seed road: validate one file and exit.
#      This is the road scripts/fetch-cores.sh runs before
#      packaging.
#   3. APK road setup: arguments, pins.env, required tools,
#      pinned fingerprint shape, aapt2 and apksigner lookup.
#   4. Badging: versionName, exactly one ABI, and that
#      ABI split versionCode against the code base.
#   5. Contents: seed asset and every core for that ABI
#      present exactly once, no foreign ABI folder.
#   6. Seed bytes: extract the asset and re-run section 1
#      on what actually shipped.
#   7. Native API floor: ELF Android note of every shipped
#      library at or below minSdk (also the --native-api
#      road scripts/fetch-cores.sh runs on the fetched and
#      rebuilt cores before packaging).
#   8. --release only: signing certificate fingerprint
#      against the pin.
set -euo pipefail

cd "$(dirname "$0")/.."

# The seed validator, shared by fetch-cores.sh (before
# packaging) and by the APK contents guard below (on the
# extracted asset). Faithful to the app road: ListSeed.read
# refuses a body over 16 MiB (exactly 16 MiB is allowed, the
# same boundary the cache and the list fetch use) and
# ListSeed.isUsableListBody counts the exact distinct
# parseable configs ProxyLink.parseAll returns, floor 1000.
# The python below is ProxyLink.parse/parseAll translated
# rule for rule: same schemes, same host and port checks,
# same vmess and shadowsocks forms, same base64 blob
# expansion, same verbatim-distinct dedupe. The one named
# difference: parseAll stops at its 32768 candidate cap, this
# counter does not, because the guard must report the exact
# distinct count; the cap sits far above the 1000 floor, so
# the pass/fail verdict is identical either way.
validate_seed() {
  python3 - "$1" <<'PYEOF'
import base64
import re
import sys
import unicodedata

# Mirror map. Constants and the size cap mirror ListSeed
# (16 MiB, floor 1000) and ProxyLink (8192 char lines).
MAX_BYTES = 16 * 1024 * 1024
MIN_CONFIGS = 1000
MAX_LINE_CHARS = 8192

path = sys.argv[1]
try:
    with open(path, "rb") as handle:
        data = handle.read()
except OSError as error:
    print(f"::error::Seed list {path} unreadable: {error}", file=sys.stderr)
    sys.exit(1)
if len(data) > MAX_BYTES:
    print(
        f"::error::Seed list unusable: {len(data)} bytes, over the "
        f"16 MiB ({MAX_BYTES} byte) cap the app itself enforces",
        file=sys.stderr,
    )
    sys.exit(1)
# ListSeed.read decodes UTF-8 with replacement, then parses.
body = data.decode("utf-8", errors="replace")


# Character and encoding helpers, mirroring ProxyLink's
# length counting (Kotlin chars are UTF-16 units), digit
# and letter classes, base64 and strict UTF-8 decoding.
def utf16_len(text):
    return len(text.encode("utf-16-le", errors="surrogatepass")) // 2


def is_digit(char):
    return unicodedata.category(char) == "Nd"


def is_letter_or_digit(char):
    return unicodedata.category(char).startswith("L") or is_digit(char)


def decode_base64(text):
    cleaned = "".join(c for c in text if not c.isspace())
    cleaned = cleaned.replace("-", "+").replace("_", "/")
    padded = cleaned + "=" * ((4 - len(cleaned) % 4) % 4)
    try:
        return base64.b64decode(padded, validate=True)
    except Exception:
        return None


def decode_utf8_strict(raw):
    try:
        return raw.decode("utf-8")
    except UnicodeDecodeError:
        return None


# Host and port validators, mirroring ProxyLink
# isValidIpv4, isValidIpv6, isValidHost and parseHostPort,
# including bracketed IPv6 and per-protocol default ports.
def is_valid_ipv4(host):
    parts = host.split(".")
    return len(parts) == 4 and all(
        part
        and len(part) <= 3
        and all("0" <= c <= "9" for c in part)
        and (len(part) == 1 or part[0] != "0")
        and int(part) <= 255
        for part in parts
    )


def is_valid_ipv6(host):
    if not host or "%" in host:
        return False
    if host.count(":") < 2:
        return False
    double = host.find("::")
    if double >= 0 and host.find("::", double + 2) >= 0:
        return False
    if ":::" in host:
        return False
    if host.startswith(":") and not host.startswith("::"):
        return False
    if host.endswith(":") and not host.endswith("::"):
        return False
    groups = 0
    parts = host.split(":")
    for index, part in enumerate(parts):
        if not part:
            continue
        if "." in part:
            if index != len(parts) - 1 or not is_valid_ipv4(part):
                return False
            groups += 2
        else:
            if len(part) > 4 or any(
                c not in "0123456789abcdefABCDEF" for c in part
            ):
                return False
            groups += 1
    return groups <= 7 if double >= 0 else groups == 8


def is_valid_host(host):
    if not host or len(host) > 253:
        return False
    if ":" in host:
        return is_valid_ipv6(host)
    if all(is_digit(c) or c == "." for c in host):
        return is_valid_ipv4(host)
    if host.startswith("0x") and all(
        c in "0123456789abcdefABCDEF" for c in host[2:]
    ):
        return False
    labels = host[:-1].split(".") if host.endswith(".") else host.split(".")
    if any(not label or len(label) > 63 for label in labels):
        return False
    if all(is_digit(c) for c in labels[-1]):
        return False
    return all(
        is_letter_or_digit(label[0])
        and is_letter_or_digit(label[-1])
        and all(is_letter_or_digit(c) or c in "-_" for c in label)
        for label in labels
    )


def parse_port(text):
    if not re.fullmatch(r"[+-]?\d+", text):
        return None
    port = int(text)
    return port if 1 <= port <= 65535 else None


def parse_host_port(text, default_port):
    if not text:
        return None
    if text.startswith("["):
        close = text.find("]")
        if close < 0:
            return None
        host = text[1:close].lower()
        if not is_valid_host(host):
            return None
        rest = text[close + 1:]
        if not rest:
            return host, default_port
        if rest.startswith(":"):
            port = parse_port(rest[1:])
            return (host, port) if port is not None else None
        return None
    colon = text.rfind(":")
    if colon < 0:
        if ":" in text:
            return None
        host = text.lower()
        return (host, default_port) if is_valid_host(host) else None
    port = parse_port(text[colon + 1:])
    if port is None:
        return None
    host = text[:colon].lower()
    if ":" in host or not is_valid_host(host):
        return None
    return host, port


# Authority and vmess JSON field extraction, mirroring
# ProxyLink authorityOf and jsonField. The JSON reader is
# deliberately the app one, not a real JSON parser, so a
# field shape the app misreads is misread here the same.
def authority_of(before_fragment):
    head = before_fragment.split("?", 1)[0]
    at = head.rfind("@")
    if at < 0:
        return head.split("/", 1)[0]
    slash = head.find("/", at)
    return head[:slash] if slash >= 0 else head


def json_field(json, key):
    search_from = 0
    needle = '"' + key + '"'
    while True:
        key_at = json.find(needle, search_from)
        if key_at < 0:
            return None
        i = key_at + len(key) + 2
        while i < len(json) and json[i].isspace():
            i += 1
        if i >= len(json) or json[i] != ":":
            search_from = key_at + 1
            continue
        i += 1
        while i < len(json) and json[i].isspace():
            i += 1
        if i >= len(json):
            return None
        if json[i] == '"':
            out = []
            i += 1
            while i < len(json):
                char = json[i]
                if char == "\\" and i + 1 < len(json):
                    esc = json[i + 1]
                    escapes = {
                        "n": "\n", "t": "\t", "r": "\r",
                        "b": "\b", "f": "\f",
                    }
                    if esc in escapes:
                        out.append(escapes[esc])
                    elif esc == "u":
                        hex_text = json[i + 2:i + 6]
                        code = None
                        if len(hex_text) == 4 and all(
                            c in "0123456789abcdefABCDEF" for c in hex_text
                        ):
                            code = int(hex_text, 16)
                        if code is not None:
                            out.append(chr(code))
                            i += 4
                        else:
                            out.append("u")
                    else:
                        out.append(esc)
                    i += 2
                elif char == '"':
                    return "".join(out)
                else:
                    out.append(char)
                    i += 1
            return None
        start = i
        while i < len(json) and (json[i].isdigit() or json[i] == "-"):
            i += 1
        if i == start:
            return None
        if i < len(json) and json[i] in ".eE":
            return None
        return json[start:i]


# Per-protocol forms, mirroring ProxyLink parseVmess and
# parseShadowsocks: vmess needs add, port, net and id;
# shadowsocks takes both the userinfo and legacy forms.
def parse_vmess(rest):
    payload = rest.split("#", 1)[0]
    raw = decode_base64(payload.strip())
    json = decode_utf8_strict(raw) if raw is not None else None
    if json is None:
        return False
    server_field = json_field(json, "add")
    if server_field is None:
        return False
    server = server_field.strip()
    if server.startswith("[") and server.endswith("]") and len(server) >= 2:
        server = server[1:-1]
    server = server.lower()
    if not server or not is_valid_host(server):
        return False
    port_field = json_field(json, "port")
    if port_field is None or parse_port(port_field) is None:
        return False
    if not json_field(json, "net"):
        return False
    if not json_field(json, "id"):
        return False
    return True


def parse_shadowsocks(before_fragment):
    head = before_fragment.split("?", 1)[0]
    if "@" in head:
        authority = authority_of(before_fragment)
        at = authority.rfind("@")
        if at <= 0:
            return False
        userinfo = authority[:at]
        if ":" not in userinfo:
            raw = decode_base64(userinfo)
            if raw is None or decode_utf8_strict(raw) is None:
                return False
        return parse_host_port(authority[at + 1:], 8388) is not None
    raw = decode_base64(head)
    decoded = decode_utf8_strict(raw) if raw is not None else None
    if decoded is None and head.endswith("/"):
        raw = decode_base64(head[:-1])
        decoded = decode_utf8_strict(raw) if raw is not None else None
    if decoded is None:
        return False
    inner_at = decoded.rfind("@")
    if inner_at <= 0:
        return False
    tail = decoded[inner_at + 1:]
    if tail.endswith("/"):
        tail = tail[:-1]
    return parse_host_port(tail, 8388) is not None


# One link, mirroring ProxyLink.parse verdicts only: the
# counter needs parseable or not, never the candidate
# fields, so names, regions and credentials are not built.
def parse_link(raw_link):
    link = raw_link.strip()
    if utf16_len(link) > MAX_LINE_CHARS:
        return False
    scheme_end = link.find("://")
    if scheme_end <= 0:
        return False
    scheme = link[:scheme_end].lower()
    if scheme not in ("vless", "vmess", "trojan", "ss", "hysteria2", "hy2"):
        return False
    rest = link[scheme_end + 3:]
    if scheme == "vmess":
        return parse_vmess(rest)
    before_fragment = rest.split("#", 1)[0]
    if scheme == "ss":
        return parse_shadowsocks(before_fragment)
    authority = authority_of(before_fragment)
    at = authority.rfind("@")
    if at <= 0:
        return False
    return parse_host_port(authority[at + 1:], 443) is not None


# Bulk reading, mirroring ProxyLink.parseAll and its
# collectLines: verbatim-distinct dedupe, comment and
# overlong lines skipped, one level of base64 blob
# expansion, then the whole-body blob fallback. The one
# named difference from the app stands in the shell
# comment above: no 32768 candidate cap here.
seen = set()
count = 0


def collect(text, depth):
    global count
    for line in re.split(r"\r\n|\r|\n", text):
        trimmed = line.strip()
        if not trimmed or trimmed.startswith("#"):
            continue
        if utf16_len(trimmed) > MAX_LINE_CHARS:
            continue
        if "://" in trimmed:
            if trimmed in seen:
                continue
            if parse_link(trimmed):
                seen.add(trimmed)
                count += 1
            continue
        if depth == 0 and utf16_len(trimmed) >= 20:
            raw = decode_base64(trimmed)
            decoded = decode_utf8_strict(raw) if raw is not None else None
            if decoded is not None and "://" in decoded:
                collect(decoded, depth + 1)


collect(body, 0)
if count == 0 and utf16_len(body) <= 32 * 1024 * 1024:
    raw = decode_base64(body.strip())
    decoded = decode_utf8_strict(raw) if raw is not None else None
    if decoded is not None and "://" in decoded:
        collect(decoded, 1)

# Verdict: exact distinct parseable count against the
# floor, the same pass or fail ListSeed.isUsableListBody
# gives the app on the same bytes.
if count < MIN_CONFIGS:
    print(
        f"::error::Seed list unusable: {count} distinct parseable "
        f"configs, {len(data)} bytes (need at least {MIN_CONFIGS} "
        f"distinct parseable configs, at most {MAX_BYTES} bytes)",
        file=sys.stderr,
    )
    sys.exit(1)
print(f"Seed list OK: {count} distinct parseable configs, {len(data)} bytes")
PYEOF
}

# The native API floor, shared by fetch-cores.sh (on the
# cores as they land in jniLibs and the rebuilt AAR) and by
# the APK guard below (on the extracted libraries). The
# floor is read from both owners and they must agree:
# minSdk in app/build.gradle.kts is what Android enforces
# at install, CORE_ANDROID_API in scripts/pins.env is what
# the cores are built for. A drift between them fails here
# instead of shipping cores above the claimed floor.
native_api_floor() {
  local assignments floor
  assignments="$(grep -cE '^[[:space:]]*minSdk[[:space:]]*=' app/build.gradle.kts || true)"
  if [ "$assignments" -ne 1 ]; then
    echo "::error::app/build.gradle.kts must carry exactly one minSdk assignment (found $assignments)" >&2
    return 1
  fi
  floor="$(sed -n 's/^[[:space:]]*minSdk[[:space:]]*=[[:space:]]*\([0-9][0-9]*\).*/\1/p' app/build.gradle.kts)"
  if [ -z "$floor" ]; then
    echo "::error::Could not read minSdk from app/build.gradle.kts" >&2
    return 1
  fi
  if [ "$floor" != "${CORE_ANDROID_API:-}" ]; then
    echo "::error::minSdk $floor in app/build.gradle.kts does not match CORE_ANDROID_API ${CORE_ANDROID_API:-unset} in scripts/pins.env" >&2
    return 1
  fi
  printf '%s' "$floor"
}

# ELF Android-note reader. Parses program headers only
# (PT_NOTE for .note.android.ident, PT_DYNAMIC/PT_LOAD for
# DT_NEEDED), so stripped section headers cannot hide the
# note. Little-endian ARM and AArch64, the shipped ABIs.
check_native_api() {
  local floor
  floor="$(native_api_floor)" || exit 1
  python3 - "$floor" "$@" <<'PYEOF'
import os
import struct
import sys

floor = int(sys.argv[1])
failed = False
for path in sys.argv[2:]:
    name = os.path.basename(path)
    data = open(path, "rb").read()
    if len(data) < 64 or data[:4] != b"\x7fELF" or data[5] != 1:
        print(f"::error::{path} is not a little-endian ELF file", file=sys.stderr)
        failed = True
        continue
    is64 = data[4] == 2
    if is64:
        phoff = struct.unpack_from("<Q", data, 32)[0]
        phentsize, phnum = struct.unpack_from("<HH", data, 54)
    else:
        phoff = struct.unpack_from("<I", data, 28)[0]
        phentsize, phnum = struct.unpack_from("<HH", data, 42)
    api = None
    needed = []
    loads = []
    dynamic = None
    for i in range(phnum):
        off = phoff + i * phentsize
        p_type = struct.unpack_from("<I", data, off)[0]
        if is64:
            p_offset, p_vaddr = struct.unpack_from("<QQ", data, off + 8)
            p_filesz = struct.unpack_from("<Q", data, off + 32)[0]
        else:
            p_offset, p_vaddr = struct.unpack_from("<II", data, off + 4)
            p_filesz = struct.unpack_from("<I", data, off + 16)[0]
        if p_type == 1:  # PT_LOAD
            loads.append((p_vaddr, p_offset, p_filesz))
        elif p_type == 2:  # PT_DYNAMIC
            dynamic = (p_offset, p_filesz)
        elif p_type == 4:  # PT_NOTE
            pos, end = p_offset, p_offset + p_filesz
            while pos + 12 <= end:
                namesz, descsz, n_type = struct.unpack_from("<III", data, pos)
                name_off = pos + 12
                desc_off = name_off + ((namesz + 3) & ~3)
                if data[name_off:name_off + namesz] == b"Android\x00" and n_type == 1 and descsz >= 4:
                    api = struct.unpack_from("<I", data, desc_off)[0]
                pos = desc_off + ((descsz + 3) & ~3)
    if dynamic is not None:
        d_off, d_size = dynamic
        entry = 16 if is64 else 8
        strtab = None
        needed_offs = []
        for pos in range(d_off, d_off + d_size, entry):
            if is64:
                tag, val = struct.unpack_from("<qQ", data, pos)
            else:
                tag, val = struct.unpack_from("<iI", data, pos)
            if tag == 0:
                break
            if tag == 5:  # DT_STRTAB
                strtab = val
            elif tag == 1:  # DT_NEEDED
                needed_offs.append(val)
        if strtab is not None and needed_offs:
            str_off = None
            for vaddr, offset, filesz in loads:
                if vaddr <= strtab < vaddr + filesz:
                    str_off = offset + (strtab - vaddr)
                    break
            if str_off is not None:
                for rel in needed_offs:
                    end = data.find(b"\x00", str_off + rel)
                    needed.append(data[str_off + rel:end].decode("utf-8", "replace"))
    if api is None:
        if name == "libzeptun.so" and not needed:
            print(f"Native API OK: {path} carries no Android note and no DT_NEEDED (Zeptun core exception)")
        else:
            print(f"::error::{path} carries no Android API note (DT_NEEDED: {needed or 'none'}); only the dependency-free Zeptun core may ship noteless", file=sys.stderr)
            failed = True
    elif api > floor:
        print(f"::error::{path} is built for Android API {api}, above the API {floor} floor; it will not load on Android 8", file=sys.stderr)
        failed = True
    else:
        print(f"Native API OK: {path} built for Android API {api} (floor {floor})")
sys.exit(1 if failed else 0)
PYEOF
}

if [ "${1:-}" = "--validate-seed" ]; then
  if [ "$#" -ne 2 ]; then
    echo "::error::usage: verify-apk.sh --validate-seed <file>" >&2
    exit 1
  fi
  validate_seed "$2"
  exit 0
fi

# shellcheck disable=SC1091
. scripts/pins.env

if [ "${1:-}" = "--native-api" ]; then
  shift
  if [ "$#" -lt 1 ]; then
    echo "::error::usage: verify-apk.sh --native-api <lib.so> [...]" >&2
    exit 1
  fi
  check_native_api "$@"
  exit 0
fi

if [ "$#" -lt 1 ] || [ "$#" -gt 2 ]; then
  echo "::error::usage: verify-apk.sh <apk> [--release]" >&2
  exit 1
fi
apk="$1"
release="${2:-}"
if [ -n "$release" ] && [ "$release" != "--release" ]; then
  echo "::error::usage: verify-apk.sh <apk> [--release]" >&2
  exit 1
fi
if [ ! -s "$apk" ]; then
  echo "::error::APK not found or empty: $apk" >&2
  exit 1
fi
for tool in unzip python3; do
  command -v "$tool" >/dev/null 2>&1 || {
    echo "::error::$tool is required but not on PATH" >&2
    exit 1
  }
done

# The pinned fingerprint must be a whole SHA-256 digest
# before it is compared to anything: a truncated or empty
# pin would otherwise match by substring or by accident.
pinned_fingerprint="$(printf '%s' "${EXPECTED_SIGNING_CERT_SHA256:-}" | tr 'A-F' 'a-f')"
if ! printf '%s' "$pinned_fingerprint" | grep -Eq '^[0-9a-f]{64}$'; then
  echo "::error::EXPECTED_SIGNING_CERT_SHA256 in scripts/pins.env is not a 64-digit hex SHA-256 fingerprint" >&2
  exit 1
fi

find_tool() {
  if command -v "$1" >/dev/null 2>&1; then
    command -v "$1"
    return
  fi
  for root in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}"; do
    if [ -n "$root" ] && [ -d "$root/build-tools" ]; then
      # Newest build-tools wins.
      found="$(ls -d "$root"/build-tools/*/ 2>/dev/null | sort -V | tail -n 1)"
      if [ -n "$found" ] && [ -x "${found}$1" ]; then
        echo "${found}$1"
        return
      fi
    fi
  done
  echo "::error::$1 not found on PATH or under ANDROID_HOME build-tools" >&2
  exit 1
}

aapt2="$(find_tool aapt2)"
apksigner="$(find_tool apksigner)"

# Anchored, exactly one each: a comment or a buildConfigField
# mentioning versionName must never be read as the version,
# and a second assignment must never hide behind the first.
name_assignments="$(grep -cE '^[[:space:]]*versionName[[:space:]]*=' app/build.gradle.kts || true)"
code_assignments="$(grep -cE '^val baseVersionCode[[:space:]]*=' app/build.gradle.kts || true)"
if [ "$name_assignments" -ne 1 ] || [ "$code_assignments" -ne 1 ]; then
  echo "::error::app/build.gradle.kts must carry exactly one versionName assignment and one val baseVersionCode (found $name_assignments and $code_assignments)" >&2
  exit 1
fi
expected_name="$(sed -n 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' app/build.gradle.kts)"
base_code="$(sed -n 's/^val baseVersionCode[[:space:]]*=[[:space:]]*\([0-9][0-9]*\).*/\1/p' app/build.gradle.kts)"
if [ -z "$expected_name" ] || [ -z "$base_code" ]; then
  echo "::error::Could not read versionName/baseVersionCode from app/build.gradle.kts" >&2
  exit 1
fi

# Section 4: badging against the code version and ABI.
badging="$("$aapt2" dump badging "$apk")"
package_line="$(printf '%s\n' "$badging" | grep '^package:' | head -n 1)"
apk_name="$(printf '%s' "$package_line" | sed -n "s/.*versionName='\([^']*\)'.*/\1/p")"
apk_code="$(printf '%s' "$package_line" | sed -n "s/.*versionCode='\([^']*\)'.*/\1/p")"
if [ "$apk_name" != "$expected_name" ]; then
  echo "::error::APK versionName $apk_name does not match code versionName $expected_name" >&2
  exit 1
fi
floor="$(native_api_floor)"
sdk_line="$(printf '%s\n' "$badging" | grep '^sdkVersion:' | head -n 1 || true)"
apk_sdk="$(printf '%s' "$sdk_line" | sed -n "s/.*sdkVersion:'\([0-9][0-9]*\)'.*/\1/p")"
if [ "$apk_sdk" != "$floor" ]; then
  echo "::error::APK sdkVersion $apk_sdk does not match the API $floor floor (minSdk and CORE_ANDROID_API)" >&2
  exit 1
fi
native_line="$(printf '%s\n' "$badging" | grep '^native-code:' | head -n 1 || true)"
case "$native_line" in
  "native-code: 'arm64-v8a'") abi="arm64-v8a"; offset=1 ;;
  "native-code: 'armeabi-v7a'") abi="armeabi-v7a"; offset=2 ;;
  *)
    echo "::error::APK native code is [$native_line], expected exactly arm64-v8a or armeabi-v7a" >&2
    exit 1
    ;;
esac
expected_code=$((base_code + offset))
if [ "$apk_code" != "$expected_code" ]; then
  echo "::error::APK versionCode $apk_code does not match $abi split code $expected_code (base $base_code + $offset)" >&2
  exit 1
fi
echo "APK badging OK: versionName $apk_name, versionCode $apk_code, sdkVersion $apk_sdk, native-code $abi"

# Contents guard: the seed list and every bundled core for
# this ABI must be inside the APK exactly once, and no other
# ABI's native folder may ride along. A duplicated entry is
# refused outright: which copy Android would read is not a
# question a release build gets to leave open. A split that
# silently lost a core fails here, not on a phone.
listing="$(unzip -Z1 "$apk")"
for entry in \
  "assets/mixed_seed.txt" \
  "lib/$abi/libaether.so" \
  "lib/$abi/libgojni.so" \
  "lib/$abi/libzeptun.so" \
  "lib/$abi/libzeptun-jni.so" \
  "lib/$abi/libhev-socks5-tunnel.so"; do
  entry_count="$(printf '%s\n' "$listing" | grep -cxF "$entry" || true)"
  if [ "$entry_count" -ne 1 ]; then
    echo "::error::APK $apk carries $entry_count copies of $entry, expected exactly one" >&2
    exit 1
  fi
done
foreign="$(printf '%s\n' "$listing" | grep '^lib/' | grep -v "^lib/$abi/" || true)"
if [ -n "$foreign" ]; then
  echo "::error::APK $apk carries foreign native libraries: $foreign" >&2
  exit 1
fi

# The seed asset itself, extracted and put through the same
# validator fetch-cores.sh ran before packaging: presence in
# the listing proves nothing about the bytes inside.
seed_extract="$(mktemp)"
trap 'rm -f "$seed_extract"' EXIT
unzip -p "$apk" "assets/mixed_seed.txt" > "$seed_extract"
validate_seed "$seed_extract"
# Zeptun bridge symbol pin on what shipped: the CI-built
# bridge must need the shared core and reference the flow
# callback. The release zip's static-copy bridge needs no
# libzeptun.so, so its return fails here, not on a phone.
jni_extract="$(mktemp)"
trap 'rm -f "$seed_extract" "$jni_extract"' EXIT
unzip -p "$apk" "lib/$abi/libzeptun-jni.so" > "$jni_extract"
python3 - "$jni_extract" <<'PYEOF'
import sys
data = open(sys.argv[1], "rb").read()
for needle in (b"libzeptun.so", b"zeptun_set_flow_callback", b"JNI_OnLoad"):
    if needle not in data:
        print(f"::error::libzeptun-jni.so lacks {needle.decode()}", file=sys.stderr)
        sys.exit(1)
PYEOF
echo "APK contents OK: seed list validated and $abi cores present, no foreign ABI"
# Native API floor on what shipped: extract every core of
# this ABI and read its ELF Android note. An API 29 core
# (the upstream release shape) fails here, before publish,
# not on an Android 8 phone.
native_extract="$(mktemp -d)"
trap 'rm -f "$seed_extract" "$jni_extract"; rm -rf "$native_extract"' EXIT
for lib in libaether.so libgojni.so libzeptun.so libzeptun-jni.so libhev-socks5-tunnel.so; do
  unzip -p "$apk" "lib/$abi/$lib" > "$native_extract/$lib"
done
check_native_api "$native_extract"/libaether.so "$native_extract"/libgojni.so \
  "$native_extract"/libzeptun.so "$native_extract"/libzeptun-jni.so \
  "$native_extract"/libhev-socks5-tunnel.so

# Section 8: release signing certificate against the pin.
if [ "$release" = "--release" ]; then
  certs="$("$apksigner" verify --print-certs "$apk")"
  digest="$(printf '%s\n' "$certs" | sed -n 's/.*certificate SHA-256 digest: *\([0-9a-fA-F]\{64\}\).*/\1/p' | head -n 1 | tr 'A-F' 'a-f')"
  if ! printf '%s' "$digest" | grep -Eq '^[0-9a-f]{64}$'; then
    echo "::error::apksigner printed no whole 64-digit hex SHA-256 certificate digest" >&2
    exit 1
  fi
  if [ "$digest" != "$pinned_fingerprint" ]; then
    echo "::error::Signing certificate $digest does not match the pinned $pinned_fingerprint. Refusing to publish an APK signed with a different key." >&2
    exit 1
  fi
  echo "Signing certificate OK: SHA-256 $digest"
fi
