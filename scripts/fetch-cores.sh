#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 the WayOut project
# Fetch and build the pinned native cores Berim bundles, plus
# the built-in seed list. Used by CI and by humans building
# from a fresh clone: the pins live in scripts/pins.env, this
# script only knows the road each core takes into the tree.
#
# Android 8 floor (API 26): the upstream Aether and
# AndroidLibXrayLite release artifacts are built for API 29
# and do not load below it, and no API 26 release artifact
# exists upstream, so both cores are rebuilt here from the
# exact upstream source commit of the pinned release tag,
# with the upstream recipe and only the API level lowered
# (gomobile -androidapi 26, cargo-ndk --platform 26). The
# Zeptun JNI bridge is likewise built for android26. hev
# already ships at API 24 and the Zeptun core carries no
# Android note and no DT_NEEDED, so those stay pinned
# downloads, verified by sha256. The last step reads the
# ELF Android note of every landed library through
# scripts/verify-apk.sh --native-api and fails above 26.
#
# Where files land (all gitignored, never committed):
#   app/libs/libv2ray.aar                              AndroidLibXrayLite,
#     rebuilt; geo assets byte-identical to the pinned
#     upstream release AAR, libgojni.so rebuilt at API 26
#     for arm64-v8a and armeabi-v7a only (the shipped splits)
#   app/src/main/jniLibs/<abi>/libaether.so            Aether,
#     rebuilt at API 26, --features tor as upstream
#   app/src/main/jniLibs/<abi>/libzeptun.so            Zeptun
#   app/src/main/jniLibs/<abi>/libzeptun-jni.so        Zeptun JNI,
#     built by scripts/build-zeptun-jni.sh at the end of
#     this fetch, never copied from the zip: the zip bridge statically
#     links its own engine copy, so the flow callback could
#     never reach the running engine through it.
#   app/src/main/jniLibs/<abi>/libhev-socks5-tunnel.so hev fallback
# <abi> is arm64-v8a and armeabi-v7a, the two shipped splits.
#   app/src/main/assets/mixed_seed.txt                 seed exit list
#
# Section map:
#   1. Setup: repo root, pins.env, required tools and exact
#      toolchain versions, temp dir with cleanup trap,
#      destination folders, removal of any previous seed
#      and of stale rebuilt cores so a failed run leaves
#      none of them behind to ship by accident.
#   2. Pinned NDK: install through sdkmanager when absent.
#      One NDK builds Aether, libgojni and the Zeptun
#      bridge, in CI and locally alike.
#   3. fetch() and clone_pinned(): the two verified roads
#      in. Downloads pass their sha256 pin before anything
#      unpacks them; source checkouts must land exactly on
#      the pinned commit before anything compiles.
#   4. AndroidLibXrayLite: pinned release AAR fetched for
#      its geo assets only, source rebuilt with gomobile
#      at API 26, assets proven byte-identical, AAR landed.
#   5. Aether: source rebuilt with cargo-ndk at API 26 per
#      ABI, static libc++ proven by the NEEDED list.
#   6. Zeptun and hev: pinned downloads, as before.
#   7. Seed list: fetch the Collector list, validate it
#      through scripts/verify-apk.sh --validate-seed (the
#      one validator, owned there), install atomically.
#   8. Zeptun JNI bridge at API 26, then the native API
#      floor check over every landed library.
#   9. Listing of what landed, for the build log.
# This script carries no parser of its own: python3 is
# required only because the validators it calls are the
# embedded Python in verify-apk.sh.
#
# CI runs this script in parts (BERIM_CORES_PART), one
# heavy core per fresh runner, because building gomobile
# plus both Rust ABIs in one job died on the hosted
# runner three times (exit 101, 2026-12-31) even with
# one cargo job, thin LTO, swap and freed disk:
#   go                  section 4 only (libv2ray.aar)
#   aether-arm64-v8a    section 5, that ABI only
#   aether-armeabi-v7a  section 5, that ABI only
#   rest                sections 6-9; the AAR and both
#                       libaether.so must already be in
#                       place (CI downloads them from
#                       the part jobs) and are proven
#                       present before anything runs
# Unset (a human fresh clone) runs every section.
set -euo pipefail

cd "$(dirname "$0")/.."
# shellcheck disable=SC1091
. scripts/pins.env

part="${BERIM_CORES_PART:-all}"
case "$part" in
  all|go|aether-arm64-v8a|aether-armeabi-v7a|rest) ;;
  *)
    echo "fetch-cores: unknown BERIM_CORES_PART '$part'" >&2
    exit 1
    ;;
esac
echo "fetch-cores part: $part"
tools="curl tar unzip sha256sum python3 git"
case "$part" in
  all) tools="$tools go cargo rustc cmake" ;;
  go) tools="$tools go" ;;
  aether-*) tools="$tools cargo rustc cmake" ;;
  rest) ;;
esac
for tool in $tools; do
  command -v "$tool" >/dev/null 2>&1 || {
    echo "fetch-cores: $tool is required but not on PATH" >&2
    echo "fetch-cores: Aether and AndroidLibXrayLite are rebuilt from pinned source for Android API $CORE_ANDROID_API" >&2
    exit 1
  }
done
# Exact toolchain pins (scripts/pins.env): a drifted Go or
# Rust would silently change the rebuilt cores, so it fails
# here by name instead. CI installs exactly these versions.
if [ "$part" = all ] || [ "$part" = go ]; then
  go_version="$(go version | awk '{print $3}')"
  if [ "$go_version" != "go$GO_VERSION" ]; then
    echo "fetch-cores: go $GO_VERSION is pinned, found $go_version" >&2
    exit 1
  fi
fi
case "$part" in
  all|aether-*)
    rust_version="$(rustc --version | awk '{print $2}')"
    if [ "$rust_version" != "$RUST_VERSION" ]; then
      echo "fetch-cores: rustc $RUST_VERSION is pinned, found $rust_version" >&2
      exit 1
    fi
    ;;
esac

work="$(mktemp -d)"
seed_tmp=""
trap 'rm -rf "$work"; [ -z "$seed_tmp" ] || rm -f "$seed_tmp"' EXIT
# The GitHub-hosted runner is small (4 cores, 16 GB RAM,
# 14 GB disk for a public repo) and this script builds two
# fat-LTO Rust ABIs after a gomobile build in one job. On
# failure, print the disk and memory state so the log shows
# whether the runner ran out of either.
trap 'echo "fetch-cores: failed; disk and memory state:" >&2; df -h . "$work" >&2 || true; free -m >&2 || true' ERR
df -h . "$work" || true

mkdir -p app/libs app/src/main/jniLibs/arm64-v8a app/src/main/jniLibs/armeabi-v7a \
  app/src/main/assets

# No stale seed or rebuilt core survives a failed run: the
# previous seed, AAR and Aether binaries are removed before
# anything is fetched, so any failure below leaves nothing
# for a later packaging step to pick up by accident. Fresh
# ones are installed only after their build proves out.
case "$part" in
  all)
    rm -f app/src/main/assets/mixed_seed.txt \
      app/src/main/assets/.mixed_seed.txt.* \
      app/libs/libv2ray.aar \
      app/src/main/jniLibs/arm64-v8a/libaether.so \
      app/src/main/jniLibs/armeabi-v7a/libaether.so
    ;;
  go)
    rm -f app/libs/libv2ray.aar
    ;;
  aether-arm64-v8a)
    rm -f app/src/main/jniLibs/arm64-v8a/libaether.so
    ;;
  aether-armeabi-v7a)
    rm -f app/src/main/jniLibs/armeabi-v7a/libaether.so
    ;;
  rest)
    # The part jobs' outputs must already stand here; a
    # missing one fails by name instead of packaging an
    # APK without that core.
    for landed in app/libs/libv2ray.aar \
      app/src/main/jniLibs/arm64-v8a/libaether.so \
      app/src/main/jniLibs/armeabi-v7a/libaether.so; do
      if [ ! -f "$landed" ]; then
        echo "fetch-cores: part 'rest' needs $landed from its part job, absent" >&2
        exit 1
      fi
    done
    rm -f app/src/main/assets/mixed_seed.txt \
      app/src/main/assets/.mixed_seed.txt.*
    # Artifact download does not promise the executable
    # bit the part job landed; restore it here.
    chmod +x app/src/main/jniLibs/arm64-v8a/libaether.so \
      app/src/main/jniLibs/armeabi-v7a/libaether.so
    ;;
esac

# Section 2: the pinned NDK, installed through sdkmanager
# only when absent, the same road CI and a fresh clone
# take. Any miss fails closed here: a fetch that cannot
# build the cores must never leave a jniLibs set a
# packaging step could ship half-built.
echo "Pinned NDK $NDK_VERSION"
sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$sdk_root" ]; then
  echo "fetch-cores: ANDROID_HOME or ANDROID_SDK_ROOT must name the Android SDK" >&2
  echo "fetch-cores: the pinned NDK $NDK_VERSION is required to build the native cores" >&2
  exit 1
fi
if [ ! -d "$sdk_root/ndk/$NDK_VERSION" ]; then
  sdkmanager=""
  for candidate in \
    "$sdk_root/cmdline-tools/latest/bin/sdkmanager" \
    "$sdk_root/tools/bin/sdkmanager"; do
    if [ -x "$candidate" ]; then
      sdkmanager="$candidate"
      break
    fi
  done
  if [ -z "$sdkmanager" ] && command -v sdkmanager >/dev/null 2>&1; then
    sdkmanager="$(command -v sdkmanager)"
  fi
  if [ -z "$sdkmanager" ]; then
    echo "fetch-cores: pinned NDK $NDK_VERSION absent and no sdkmanager found" >&2
    echo "fetch-cores: looked under $sdk_root/cmdline-tools, $sdk_root/tools and PATH" >&2
    exit 1
  fi
  echo "Installing pinned NDK $NDK_VERSION with $sdkmanager"
  # yes answers the license prompts. Its SIGPIPE exit once
  # sdkmanager stops reading must not mask the real
  # verdict, so success is judged by the NDK landing.
  yes | "$sdkmanager" "ndk;$NDK_VERSION" >/dev/null || true
  if [ ! -d "$sdk_root/ndk/$NDK_VERSION" ]; then
    echo "fetch-cores: sdkmanager did not install pinned NDK $NDK_VERSION" >&2
    exit 1
  fi
fi

ndk_home="$sdk_root/ndk/$NDK_VERSION"
export ANDROID_HOME="$sdk_root" ANDROID_SDK_ROOT="$sdk_root"
export ANDROID_NDK_HOME="$ndk_home" ANDROID_NDK_ROOT="$ndk_home"
llvm_bin="$ndk_home/toolchains/llvm/prebuilt/linux-x86_64/bin"

# Section 3: the two verified roads in.
fetch() {
  # fetch <url> <sha256> <dest>
  curl -fsSL --retry 3 -o "$3" "$1"
  echo "$2  $3" | sha256sum -c -
}
clone_pinned() {
  # clone_pinned <repo-url> <commit> <dest>
  # Shallow fetch of the exact pinned commit; the checkout
  # must prove it stands on that commit before any build.
  git init -q "$3"
  git -C "$3" remote add origin "$1"
  git -C "$3" fetch -q --depth=1 origin "$2"
  git -C "$3" checkout -q FETCH_HEAD
  local head
  head="$(git -C "$3" rev-parse HEAD)"
  if [ "$head" != "$2" ]; then
    echo "fetch-cores: $1 checked out $head, pinned commit is $2" >&2
    exit 1
  fi
}

# Section 4: AndroidLibXrayLite rebuilt at API 26. The
# pinned upstream release AAR is fetched and hash-verified
# for its geo assets only; its API 29 libgojni.so never
# ships. The rebuilt AAR must carry those assets byte for
# byte (same geo generation the log header stamps) and a
# libgojni.so per shipped ABI at or below the API floor.
if [ "$part" = all ] || [ "$part" = go ]; then
echo "AndroidLibXrayLite $LIBV2RAY_VERSION (rebuilt for Android API $CORE_ANDROID_API)"
fetch "$LIBV2RAY_URL" "$LIBV2RAY_SHA256" "$work/libv2ray-upstream.aar"
mkdir -p "$work/libv2ray-upstream"
unzip -o -q "$work/libv2ray-upstream.aar" 'assets/*.dat' -d "$work/libv2ray-upstream"
clone_pinned "$LIBV2RAY_SOURCE_URL" "$LIBV2RAY_SOURCE_COMMIT" "$work/libxray"
mkdir -p "$work/libxray/assets"
cp "$work/libv2ray-upstream/assets/"*.dat "$work/libxray/assets/"
# gomobile at the exact x/mobile version the pinned go.mod
# requires, installed into the work dir so a stray gomobile
# on PATH can never build the core instead.
mkdir -p "$work/gobin"
GOBIN="$work/gobin" go install "golang.org/x/mobile/cmd/gomobile@$GOMOBILE_VERSION"
# gomobile init installs gobind beside gomobile and bind
# looks for it on PATH: both stand in the work gobin.
PATH="$work/gobin:$PATH"
export PATH
(
  cd "$work/libxray"
  GOBIN="$work/gobin" gomobile init
  GOFLAGS=-p=2 GOMEMLIMIT=6GiB gomobile bind -v \
    -target=android/arm64,android/arm \
    -androidapi "$CORE_ANDROID_API" \
    -trimpath -ldflags='-s -w -buildid= -checklinkname=0' \
    -o "$work/libv2ray.aar" ./
)
for asset in geoip.dat geosite.dat geoip-only-cn-private.dat; do
  upstream_hash="$(sha256sum "$work/libv2ray-upstream/assets/$asset" | awk '{print $1}')"
  rebuilt_hash="$(unzip -p "$work/libv2ray.aar" "assets/$asset" | sha256sum | awk '{print $1}')"
  if [ "$upstream_hash" != "$rebuilt_hash" ]; then
    echo "fetch-cores: rebuilt libv2ray.aar asset $asset differs from the pinned upstream AAR" >&2
    exit 1
  fi
done
mkdir -p "$work/gojni/arm64-v8a" "$work/gojni/armeabi-v7a"
unzip -p "$work/libv2ray.aar" jni/arm64-v8a/libgojni.so > "$work/gojni/arm64-v8a/libgojni.so"
unzip -p "$work/libv2ray.aar" jni/armeabi-v7a/libgojni.so > "$work/gojni/armeabi-v7a/libgojni.so"
scripts/verify-apk.sh --native-api \
  "$work/gojni/arm64-v8a/libgojni.so" "$work/gojni/armeabi-v7a/libgojni.so"
mv -f "$work/libv2ray.aar" app/libs/libv2ray.aar
# The gomobile build cache and module cache are gigabytes
# the runner does not have to spare for the two Rust builds
# below, and nothing after this section needs Go. Free
# them, and the libxray clone and upstream AAR, before
# Section 5 starts.
go clean -cache -modcache || true
rm -rf "$work/libxray" "$work/libv2ray-upstream.aar" \
  "$work/libv2ray-upstream" "$work/gojni" "$work/gobin"
df -h . "$work" || true
fi

# Section 5: Aether rebuilt at API 26, the upstream release
# recipe with only the platform lowered: cargo-ndk,
# --features tor, boringssl static libc++ (proven by the
# NEEDED list, as upstream proves it). Only the aether
# binary lands, as before; the pluggable transports in the
# upstream archive never rode into Berim.
if [ "$part" = all ] || [ "${part#aether-}" != "$part" ]; then
echo "Aether $AETHER_VERSION (rebuilt for Android API $CORE_ANDROID_API)"
clone_pinned "$AETHER_SOURCE_URL" "$AETHER_SOURCE_COMMIT" "$work/aether-src"
if command -v rustup >/dev/null 2>&1; then
  rustup target add aarch64-linux-android armv7-linux-androideabi >/dev/null
fi
# cargo-ndk only runs as a cargo subcommand, so it is
# proven and invoked through `cargo ndk`, never directly.
if ! { command -v cargo-ndk >/dev/null 2>&1 && \
       cargo ndk --version 2>/dev/null | grep -q "$CARGO_NDK_VERSION"; }; then
  CARGO_BUILD_JOBS="${CARGO_BUILD_JOBS:-2}" \
    CARGO_PROFILE_RELEASE_LTO=off \
    CARGO_PROFILE_RELEASE_CODEGEN_UNITS=8 \
    cargo install cargo-ndk --locked --version "$CARGO_NDK_VERSION" \
    --root "$work/cargo-root"
  PATH="$work/cargo-root/bin:$PATH"
  export PATH
fi
build_aether() {
  # build_aether <abi> <rust-target>
  local abi="$1" target="$2"
  local under
  under="$(printf '%s' "$target" | tr '-' '_')"
  echo "Aether $abi: disk and memory before build:"
  df -h . "$work" || true
  free -m || true
  (
    cd "$work/aether-src/aether"
    # Memory ceiling, learned the hard way: upstream's
    # profile is opt-level 3, fat LTO, codegen-units=1, so
    # one rustc process codegens the whole crate graph
    # (arti, quiche, boring) at once. On the hosted runner
    # that died with exit 101 three times on 2026-12-31:
    # default jobs, then two jobs, then one job with thin
    # LTO, swap and freed disk (19 minutes in). The peak
    # is the single codegen unit, not the job count, so
    # LTO goes off and codegen splits into 8 units; two
    # cargo jobs then run smaller rustc processes. The
    # BoringSSL C++ build inside boring-sys is capped to
    # one parallel compile for the same reason. CI also
    # builds each ABI in its own fresh job. The df/free
    # prints above and the ERR trap exist so a repeat
    # names itself in the log.
    env "BORING_BSSL_RUST_CPPLIB_${under}=static:-bundle=c++" \
      CARGO_BUILD_JOBS="${CARGO_BUILD_JOBS:-2}" \
      CARGO_INCREMENTAL=0 \
      CARGO_PROFILE_RELEASE_LTO=off \
      CARGO_PROFILE_RELEASE_CODEGEN_UNITS=8 \
      CMAKE_BUILD_PARALLEL_LEVEL=1 \
      NUM_JOBS=1 \
      cargo ndk -t "$abi" --platform "$CORE_ANDROID_API" \
      build --release --features tor
  )
  local bin="$work/aether-src/aether/target/$target/release/aether"
  if [ ! -f "$bin" ]; then
    echo "fetch-cores: Aether build for $abi left no binary at $bin" >&2
    exit 1
  fi
  local needed
  needed="$("$llvm_bin/llvm-readelf" -d "$bin" | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p')"
  echo "Aether $abi NEEDED: $needed"
  if printf '%s\n' "$needed" | grep -qx 'libc++_shared.so'; then
    echo "fetch-cores: Aether $abi still needs libc++_shared.so (static libc++ link failed)" >&2
    exit 1
  fi
  cp "$bin" "app/src/main/jniLibs/$abi/libaether.so"
  chmod +x "app/src/main/jniLibs/$abi/libaether.so"
  # The binary has landed; this ABI's intermediate target
  # tree is over a gigabyte the next ABI (and Gradle after
  # it) needs as free disk on the runner.
  rm -rf "$work/aether-src/aether/target/$target"
  df -h . "$work" || true
}
if [ "$part" = all ] || [ "$part" = aether-arm64-v8a ]; then
  build_aether arm64-v8a aarch64-linux-android
fi
if [ "$part" = all ] || [ "$part" = aether-armeabi-v7a ]; then
  build_aether armeabi-v7a armv7-linux-androideabi
fi
fi

if [ "$part" = all ] || [ "$part" = rest ]; then
# Section 6: Zeptun and hev, pinned downloads. The Zeptun
# core carries no Android note and no DT_NEEDED and hev
# already ships at API 24; the floor check in section 8
# proves both on the landed bytes.
echo "Zeptun $ZEPTUN_VERSION"
fetch "$ZEPTUN_URL" "$ZEPTUN_SHA256" "$work/zeptun.zip"
unzip -o -q "$work/zeptun.zip" -d "$work/zeptun"
cp "$work/zeptun/jniLibs/arm64-v8a/libzeptun.so" \
  app/src/main/jniLibs/arm64-v8a/
cp "$work/zeptun/jniLibs/armeabi-v7a/libzeptun.so" \
  app/src/main/jniLibs/armeabi-v7a/
# The vendored header must be the pinned zip's header.
echo "$ZEPTUN_HEADER_SHA256  $work/zeptun/zeptun.h" | sha256sum -c -
# No stale bridge survives: a skipped shim build must fail
# verify, never silently ship the old static-copy bridge.
rm -f app/src/main/jniLibs/arm64-v8a/libzeptun-jni.so \
  app/src/main/jniLibs/armeabi-v7a/libzeptun-jni.so

echo "hev-socks5-tunnel $HEV_VERSION"
fetch "$HEV_URL" "$HEV_SHA256" "$work/hev-arm64.zip"
unzip -o -q "$work/hev-arm64.zip" -d "$work/hev-arm64"
cp "$work/hev-arm64/libhev-socks5-tunnel.so" app/src/main/jniLibs/arm64-v8a/
fetch "$HEV_ARMV7_URL" "$HEV_ARMV7_SHA256" "$work/hev-armv7.zip"
unzip -o -q "$work/hev-armv7.zip" -d "$work/hev-armv7"
cp "$work/hev-armv7/libhev-socks5-tunnel.so" app/src/main/jniLibs/armeabi-v7a/

# Section 7: seed list.
# Built-in seed list: the entire Collector mixed_iran.txt as
# of this build, shipped in the APK so a fresh install still
# has exit configs when the list download through the entry
# road fails. Fetched fresh here, never committed, so no
# stale snapshot rots in the repo and every release build
# carries the list as of that build. No sha pin: the list
# republishes every 12 hours by design. The guards instead:
# the fetch must succeed, the body must hold at least 1000
# distinct parseable configs (the exact count the app's own
# ProxyLink road returns, junk and verbatim duplicates never
# counted), and it must fit the app's own 16 MiB list cap,
# exactly 16 MiB included: the same boundary ListSeed, the
# cache and the list fetch enforce. The validator is the one
# scripts/verify-apk.sh owns and runs again on the extracted
# APK asset, so the fetch road and the APK road cannot
# drift. Any failure stops the build loudly rather than
# silently shipping a seedless or stale-seeded APK.
echo "Seed list mixed_iran.txt"
curl -fsSL --retry 3 --max-filesize 16777216 -o "$work/mixed_seed.txt" \
  "https://raw.githubusercontent.com/justVisiting992/xray-Config-Collector/main/mixed_iran.txt"
scripts/verify-apk.sh --validate-seed "$work/mixed_seed.txt"
# Atomic install: copy beside the destination, then rename
# over it, so the asset is never a half-written file and a
# reader never sees a torn seed.
seed_tmp="$(mktemp app/src/main/assets/.mixed_seed.txt.XXXXXX)"
cp "$work/mixed_seed.txt" "$seed_tmp"
mv -f "$seed_tmp" app/src/main/assets/mixed_seed.txt
seed_tmp=""


# Section 8: Zeptun JNI bridge at API 26. The bridge is
# built from the vendored source against the shared
# libzeptun.so landed above; the release zip's bridge is
# never used. build-zeptun-jni.sh reads the same SDK root
# and pins and fails closed on any symbol, alignment or
# header miss.
echo "Zeptun JNI bridge (NDK $NDK_VERSION, Android API $CORE_ANDROID_API)"
bash scripts/build-zeptun-jni.sh
for abi in arm64-v8a armeabi-v7a; do
  if [ ! -f "app/src/main/jniLibs/$abi/libzeptun-jni.so" ]; then
    echo "fetch-cores: libzeptun-jni.so missing for $abi after bridge build" >&2
    exit 1
  fi
done

# The native API floor over every landed library, libgojni
# included from the AAR as landed: nothing above API 26
# may reach packaging, whatever road it arrived by.
echo "Native API floor check (Android API $CORE_ANDROID_API)"
mkdir -p "$work/landed/arm64-v8a" "$work/landed/armeabi-v7a"
for abi in arm64-v8a armeabi-v7a; do
  unzip -p app/libs/libv2ray.aar "jni/$abi/libgojni.so" \
    > "$work/landed/$abi/libgojni.so"
done
scripts/verify-apk.sh --native-api \
  app/src/main/jniLibs/arm64-v8a/libaether.so \
  "$work/landed/arm64-v8a/libgojni.so" \
  app/src/main/jniLibs/arm64-v8a/libzeptun.so \
  app/src/main/jniLibs/arm64-v8a/libzeptun-jni.so \
  app/src/main/jniLibs/arm64-v8a/libhev-socks5-tunnel.so \
  app/src/main/jniLibs/armeabi-v7a/libaether.so \
  "$work/landed/armeabi-v7a/libgojni.so" \
  app/src/main/jniLibs/armeabi-v7a/libzeptun.so \
  app/src/main/jniLibs/armeabi-v7a/libzeptun-jni.so \
  app/src/main/jniLibs/armeabi-v7a/libhev-socks5-tunnel.so

fi

# Section 9: report what landed.
echo "Cores in place (part: $part):"
case "$part" in
  go) ls -l app/libs/libv2ray.aar ;;
  aether-arm64-v8a) ls -l app/src/main/jniLibs/arm64-v8a/libaether.so ;;
  aether-armeabi-v7a) ls -l app/src/main/jniLibs/armeabi-v7a/libaether.so ;;
  *) ls -l app/libs/libv2ray.aar app/src/main/jniLibs/arm64-v8a/ app/src/main/jniLibs/armeabi-v7a/ app/src/main/assets/ ;;
esac
