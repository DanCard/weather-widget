#!/usr/bin/env bash
#
# Regression tests for emulator AVD rotation (scripts/lib/emulator-boot.sh) and per-AVD cache
# isolation (scripts/lib/emulator-cache.sh + scripts/emulator-tests.sh):
# 1. record_last_avd advances rotation past an already-open or -e AVD, without letting API 28/30
#    compatibility runs reset API 36 rotation.
# 2. get_emulator_avd prefers ro.boot.qemu.avd_name, falls back to `emu avd name`, rejects
#    "KO: ..." / error lines, and never falls back to ro.product.model ("sdk_gphone64_x86_64").
# 3. Cache passes are strictly per-AVD: AVD A's pass never validates AVD B; "Unknown" never hits
#    cache and never writes a per-AVD cache file; serials ("emulator-5554") never write a per-AVD
#    cache file.
# 4. A booting/offline emulator in `adb devices` never falls through into the generic
#    .last-successful-run cache on `--check-cache`.
#
# Usage: scripts/tests/emulator-rotation-and-cache.sh

set -u
ROOT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

failures=0
ok() { echo "ok   $1"; }
fail() { echo "FAIL $1"; failures=$((failures + 1)); }

# --- Setup fake git project + fake SDK ---
mkdir -p "$WORK/repo/app" "$WORK/sdk/platform-tools" "$WORK/sdk/emulator"
echo "one" > "$WORK/repo/app/Source.kt"
git -C "$WORK/repo" init -q
git -C "$WORK/repo" add app
git -C "$WORK/repo" -c user.name=t -c user.email=t@t commit -qm init

cat > "$WORK/sdk/emulator/emulator" <<'EOF'
#!/usr/bin/env bash
if [ "${1:-}" = "-list-avds" ]; then
    printf '%s\n' Generic_Foldable_API36 Medium_Phone_API_36 Pixel_Tablet_API36 Medium_Phone_API_28
fi
EOF
chmod +x "$WORK/sdk/emulator/emulator"

# Fake adb driven by env vars (FAKE_ADB_DEVICES, FAKE_AVD_PROP, FAKE_EMU_AVD_NAME, FAKE_MODEL)
cat > "$WORK/sdk/platform-tools/adb" <<'EOF'
#!/usr/bin/env bash
if [ "${1:-}" = "devices" ]; then
    printf 'List of devices attached\n'
    [ -n "${FAKE_ADB_DEVICES:-}" ] && printf '%b\n' "$FAKE_ADB_DEVICES"
    exit 0
fi
if [ "${1:-}" = "-s" ]; then
    shift 2
fi
case "$*" in
    "shell getprop ro.boot.qemu.avd_name")
        printf '%s\n' "${FAKE_AVD_PROP:-}"
        ;;
    "shell getprop ro.product.model")
        printf '%s\n' "${FAKE_MODEL:-sdk_gphone64_x86_64}"
        ;;
    "emu avd name")
        printf '%b\n' "${FAKE_EMU_AVD_NAME:-}"
        ;;
esac
EOF
chmod +x "$WORK/sdk/platform-tools/adb"

PROJECT_DIR="$WORK/repo"
BOOT_AVD_STATE="$WORK/repo/logs/.last-booted-avd"
# shellcheck source=../lib/emulator-cache.sh
source "$ROOT_DIR/scripts/lib/emulator-cache.sh"
# shellcheck source=../lib/emulator-boot.sh
source "$ROOT_DIR/scripts/lib/emulator-boot.sh"
FAKE_ADB="$WORK/sdk/platform-tools/adb"

# --- Test 1: rotation + record_last_avd ---
pick_boot_avd "$FAKE_ADB"
[ "$BOOT_AVD" = "Generic_Foldable_API36" ] && ok "initial pick is Generic_Foldable_API36" || fail "initial pick was '$BOOT_AVD'"

# Simulate running on manually-opened Medium_Phone_API_36: rotation must advance past it to Pixel_Tablet_API36.
record_last_avd "Medium_Phone_API_36"
pick_boot_avd "$FAKE_ADB"
[ "$BOOT_AVD" = "Pixel_Tablet_API36" ] && ok "record_last_avd advances rotation past Medium_Phone_API_36 to Pixel_Tablet_API36" || fail "expected Pixel_Tablet_API36, got '$BOOT_AVD'"

# Running a compatibility AVD (API 28) must NOT reset the API 36 rotation (next should wrap to Generic_Foldable_API36).
record_last_avd "Medium_Phone_API_28"
pick_boot_avd "$FAKE_ADB"
[ "$BOOT_AVD" = "Generic_Foldable_API36" ] && ok "non-rotating API 28 AVD leaves API 36 rotation intact" || fail "expected Generic_Foldable_API36, got '$BOOT_AVD'"

# --- Test 2: get_emulator_avd reliability ---
avd=$(FAKE_AVD_PROP="Pixel_Tablet_API36" FAKE_EMU_AVD_NAME="KO: missing auth" get_emulator_avd emulator-5554 "$FAKE_ADB")
[ "$avd" = "Pixel_Tablet_API36" ] && ok "get_emulator_avd prefers ro.boot.qemu.avd_name even if emu console returns KO" || fail "got '$avd'"

avd=$(FAKE_AVD_PROP="" FAKE_EMU_AVD_NAME="Medium_Phone_API_28\nOK" get_emulator_avd emulator-5554 "$FAKE_ADB")
[ "$avd" = "Medium_Phone_API_28" ] && ok "get_emulator_avd falls back to emu avd name when prop is empty" || fail "got '$avd'"

avd=$(FAKE_AVD_PROP="" FAKE_EMU_AVD_NAME="KO: could not connect" FAKE_MODEL="sdk_gphone64_x86_64" get_emulator_avd emulator-5554 "$FAKE_ADB")
[ "$avd" = "Unknown" ] && ok "get_emulator_avd rejects KO: error and does not fall back to generic model" || fail "got '$avd'"

# --- Test 3: strict per-AVD cache isolation ---
fp=$(compute_emulator_fingerprint "$WORK/repo")
write_emulator_cache ALL Medium_Phone_API_36 135 135 0 0 0 40 log "$WORK/repo" "$fp"

if is_emulator_cache_valid "" Medium_Phone_API_36 true "$WORK/repo"; then
    ok "Medium_Phone_API_36 cache hit matches Medium_Phone_API_36"
else
    fail "Medium_Phone_API_36 should be cached"
fi

if is_emulator_cache_valid "" Pixel_Tablet_API36 true "$WORK/repo"; then
    fail "Pixel_Tablet_API36 falsely hit Medium_Phone_API_36 cache"
else
    ok "Pixel_Tablet_API36 does not hit Medium_Phone_API_36 cache"
fi

write_emulator_cache ALL Unknown 135 135 0 0 0 40 log "$WORK/repo" "$fp"
if [ -f "$(get_emulator_cache_file Unknown)" ]; then
    fail "Unknown should not create per-AVD cache file"
else
    ok "Unknown does not create per-AVD cache file"
fi
if is_emulator_cache_valid "" Unknown true "$WORK/repo"; then
    fail "Unknown should never validate as cached"
else
    ok "Unknown never validates as cached"
fi

write_emulator_cache ALL emulator-5554 135 135 0 0 0 40 log "$WORK/repo" "$fp"
if [ -f "$(get_emulator_cache_file emulator-5554)" ]; then
    fail "ADB serial emulator-5554 should not create per-AVD cache file"
else
    ok "ADB serial emulator-5554 does not create per-AVD cache file"
fi

# --- Test 4: emulator-tests.sh --check-cache with offline/booting emulator ---
# Seed a valid cache for Medium_Phone_API_36 in the real repo? No — run against isolated copy using WORK/repo!
mkdir -p "$WORK/repo/scripts/lib"
cp "$ROOT_DIR/scripts/emulator-tests.sh" "$WORK/repo/scripts/emulator-tests.sh"
cp "$ROOT_DIR/scripts/lib/"*.sh "$WORK/repo/scripts/lib/"
chmod +x "$WORK/repo/scripts/emulator-tests.sh"
# Re-seed Medium_Phone_API_36 pass in WORK/repo
write_emulator_cache ALL Medium_Phone_API_36 135 135 0 0 0 40 log "$WORK/repo" "$fp"

# Case 4a: offline booting emulator must NOT hit Medium_Phone_API_36 generic cache
if ADB_BIN="$FAKE_ADB" EMU_BIN="$WORK/sdk/emulator/emulator" EMULATOR_IGNORE_PGREP=1 \
    FAKE_ADB_DEVICES='emulator-5554\toffline' \
    "$WORK/repo/scripts/emulator-tests.sh" --check-cache >/dev/null 2>&1; then
    fail "offline booting emulator falsely reported cached"
else
    ok "offline booting emulator does not fall through to generic cache"
fi

# Case 4b: connected different emulator (Pixel_Tablet_API36) must NOT hit Medium_Phone_API_36 cache
if ADB_BIN="$FAKE_ADB" EMU_BIN="$WORK/sdk/emulator/emulator" EMULATOR_IGNORE_PGREP=1 \
    FAKE_ADB_DEVICES='emulator-5554\tdevice' FAKE_AVD_PROP="Pixel_Tablet_API36" \
    "$WORK/repo/scripts/emulator-tests.sh" --check-cache >/dev/null 2>&1; then
    fail "connected Pixel_Tablet_API36 falsely reported cached from Medium_Phone_API_36"
else
    ok "connected Pixel_Tablet_API36 reports uncached when only Medium_Phone_API_36 passed"
fi

# Case 4c: connected same emulator (Medium_Phone_API_36) DOES hit cache
if ADB_BIN="$FAKE_ADB" EMU_BIN="$WORK/sdk/emulator/emulator" EMULATOR_IGNORE_PGREP=1 \
    FAKE_ADB_DEVICES='emulator-5554\tdevice' FAKE_AVD_PROP="Medium_Phone_API_36" \
    "$WORK/repo/scripts/emulator-tests.sh" --check-cache >/dev/null 2>&1; then
    ok "connected Medium_Phone_API_36 reports cached"
else
    fail "connected Medium_Phone_API_36 should report cached"
fi

# --- Test 5: no-emulator cache requires ALL installed rotating AVDs ---
# Currently only Medium_Phone_API_36 is cached (Generic_Foldable_API36 and Pixel_Tablet_API36 are not).
if ADB_BIN="$FAKE_ADB" EMU_BIN="$WORK/sdk/emulator/emulator" EMULATOR_IGNORE_PGREP=1 \
    FAKE_ADB_DEVICES="" \
    "$WORK/repo/scripts/emulator-tests.sh" --check-cache >/dev/null 2>&1; then
    fail "no-emulator --check-cache should NOT report cached when only 1 of 3 AVDs passed"
else
    ok "no-emulator --check-cache stays uncached when only 1 of 3 rotating AVDs passed"
fi

# Cache Generic_Foldable_API36 as well -> 2 of 3 cached -> still uncached, and next_uncached_boot_avd picks Pixel_Tablet_API36.
write_emulator_cache ALL Generic_Foldable_API36 135 135 0 0 0 40 log "$WORK/repo" "$fp"
if ADB_BIN="$FAKE_ADB" EMU_BIN="$WORK/sdk/emulator/emulator" EMULATOR_IGNORE_PGREP=1 \
    FAKE_ADB_DEVICES="" \
    "$WORK/repo/scripts/emulator-tests.sh" --check-cache >/dev/null 2>&1; then
    fail "no-emulator --check-cache should NOT report cached when only 2 of 3 AVDs passed"
else
    ok "no-emulator --check-cache stays uncached when 2 of 3 rotating AVDs passed"
fi

EMU_BIN="$WORK/sdk/emulator/emulator" next_u=$(next_uncached_boot_avd "$FAKE_ADB" "" "$WORK/repo")
[ "$next_u" = "Pixel_Tablet_API36" ] && ok "next_uncached_boot_avd picks the remaining uncached AVD (Pixel_Tablet_API36)" || fail "expected Pixel_Tablet_API36, got '$next_u'"

# Cache the 3rd AVD (Pixel_Tablet_API36) -> NOW all 3 rotating AVDs are cached -> --check-cache exits 0!
write_emulator_cache ALL Pixel_Tablet_API36 135 135 0 0 0 40 log "$WORK/repo" "$fp"
if ADB_BIN="$FAKE_ADB" EMU_BIN="$WORK/sdk/emulator/emulator" EMULATOR_IGNORE_PGREP=1 \
    FAKE_ADB_DEVICES="" \
    "$WORK/repo/scripts/emulator-tests.sh" --check-cache >/dev/null 2>&1; then
    ok "no-emulator --check-cache reports cached once all 3 rotating AVDs passed"
else
    fail "no-emulator --check-cache should report cached once all 3 rotating AVDs passed"
fi

out=$(ADB_BIN="$FAKE_ADB" EMU_BIN="$WORK/sdk/emulator/emulator" EMULATOR_IGNORE_PGREP=1 \
    FAKE_ADB_DEVICES="" "$WORK/repo/scripts/emulator-tests.sh" 2>&1)
if echo "$out" | grep -q "verified on all 3 AVDs"; then
    ok "no-emulator cached message names all 3 verified AVDs"
else
    fail "unexpected cached message: $out"
fi

[ "$failures" -eq 0 ] && echo "PASS" || { echo "$failures case(s) failed"; exit 1; }
