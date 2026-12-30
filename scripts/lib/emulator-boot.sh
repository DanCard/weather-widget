#!/usr/bin/env bash
# Shared "make sure an emulator is up" helpers, sourced by staggered-tests.sh (boots one beside the
# unit tests) and verify-apk-dex.sh (release check: boots one when none is running).
#
# Which AVD boots rotates, so every form factor gets exercised: the AVD after the one booted last,
# skipping any not installed. Remembered in BOOT_AVD_STATE; losing it just starts over at the first.
# Medium_Phone_API_28 and _30 are compatibility targets, started by hand when needed rather than
# booted here (arch/testing-strategy.md). The boot itself is emulator-tests.sh --boot-only (unlock,
# readiness), so there is one boot procedure.

_EMULATOR_BOOT_LIB_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
_EMULATOR_BOOT_PROJECT_DIR="$(cd "$_EMULATOR_BOOT_LIB_DIR/../.." && pwd)"

BOOT_AVDS=(Generic_Foldable_API36 Medium_Phone_API_36 Pixel_Tablet_API36)
BOOT_AVD_STATE="${BOOT_AVD_STATE:-$_EMULATOR_BOOT_PROJECT_DIR/logs/.last-booted-avd}"
EMULATOR_BOOT_SCRIPT="$_EMULATOR_BOOT_PROJECT_DIR/scripts/emulator-tests.sh"

# The adb binary: $ADB, the SDK's platform-tools, or whatever is on PATH.
resolve_adb() {
    local adb_bin="${ADB:-$HOME/.Android/Sdk/platform-tools/adb}"
    [ -x "$adb_bin" ] || adb_bin="$(command -v adb || true)"
    echo "$adb_bin"
}

# Serial of the first emulator in state "device" (never a phone); empty when none.
running_emulator() {
    local adb_bin="$1"
    "$adb_bin" devices 2>/dev/null | awk '$1 ~ /^emulator-[0-9]+$/ && $2 == "device" { print $1; exit }'
}

# Prints installed AVDs from BOOT_AVDS in rotation order starting after BOOT_AVD_STATE.
installed_boot_avds() {
    local adb_bin="$1" emu_bin installed last i n candidate found=0
    emu_bin="${EMU_BIN:-$(dirname "$(dirname "$adb_bin")")/emulator/emulator}"
    installed=$("$emu_bin" -list-avds 2>/dev/null)
    last=$(cat "$BOOT_AVD_STATE" 2>/dev/null)
    n=${#BOOT_AVDS[@]}
    local start=0
    for i in "${!BOOT_AVDS[@]}"; do
        [ "${BOOT_AVDS[$i]}" = "$last" ] && start=$(( (i + 1) % n ))
    done
    for i in $(seq 0 $((n - 1))); do
        candidate="${BOOT_AVDS[$(( (start + i) % n ))]}"
        if grep -qx "$candidate" <<<"$installed"; then
            echo "$candidate"
            found=1
        fi
    done
    [ "$found" -eq 1 ]
}

# The next AVD in the rotation that is installed; returns 1 when none is.
next_boot_avd() {
    local first
    first=$(installed_boot_avds "$1" | head -1)
    [ -n "$first" ] || return 1
    echo "$first"
}

# The next installed rotating AVD without a valid cache for (test_class, project_dir); returns 1
# when every installed rotating AVD is cached (or none is installed). Requires emulator-cache.sh.
next_uncached_boot_avd() {
    local adb_bin="$1" test_class="${2:-}" project_dir="${3:-$_EMULATOR_BOOT_PROJECT_DIR}" avd
    while IFS= read -r avd; do
        [ -n "$avd" ] || continue
        if ! is_emulator_cache_valid "$test_class" "$avd" true "$project_dir"; then
            echo "$avd"
            return 0
        fi
    done < <(installed_boot_avds "$adb_bin")
    return 1
}

# Returns 0 only when EVERY installed rotating AVD has a valid cache for (test_class, project_dir).
# Falls back to the generic cache only if none of BOOT_AVDS is installed.
all_boot_avds_cached() {
    local adb_bin="$1" test_class="${2:-}" project_dir="${3:-$_EMULATOR_BOOT_PROJECT_DIR}"
    local avds=() avd
    mapfile -t avds < <(installed_boot_avds "$adb_bin")
    if [ "${#avds[@]}" -eq 0 ]; then
        is_emulator_cache_valid "$test_class" "" false "$project_dir"
        return $?
    fi
    for avd in "${avds[@]}"; do
        if ! is_emulator_cache_valid "$test_class" "$avd" true "$project_dir"; then
            return 1
        fi
    done
    return 0
}

# Records an AVD in BOOT_AVD_STATE if it is in BOOT_AVDS, so the next cold boot rotates past an
# AVD that was already open, started manually, or passed via -e (without letting ad-hoc API 28/30
# compatibility runs reset the API 36 rotation).
record_last_avd() {
    local avd="${1:-}" entry
    [ -n "$avd" ] || return 0
    for entry in "${BOOT_AVDS[@]}"; do
        if [ "$entry" = "$avd" ]; then
            mkdir -p "$(dirname "$BOOT_AVD_STATE")" && echo "$avd" > "$BOOT_AVD_STATE"
            return 0
        fi
    done
    return 0
}

# Picks the next rotating AVD and fills BOOT_ARGS for `emulator-tests.sh` (--boot-only [-e avd]) and
# BOOT_AVD (empty when none is installed: emulator-tests.sh then boots its default). When
# prefer_uncached=true (requires emulator-cache.sh), picks the next uncached AVD in rotation order
# first before falling back to next_boot_avd. Recorded at the pick, not after the boot, so an AVD
# that fails to boot is not retried forever.
pick_boot_avd() {
    local adb_bin="$1" prefer_uncached="${2:-false}" test_class="${3:-}" project_dir="${4:-$_EMULATOR_BOOT_PROJECT_DIR}"
    BOOT_ARGS=(--boot-only)
    BOOT_AVD=""
    if [ "$prefer_uncached" = true ] && BOOT_AVD=$(next_uncached_boot_avd "$adb_bin" "$test_class" "$project_dir"); then
        BOOT_ARGS+=(-e "$BOOT_AVD")
        record_last_avd "$BOOT_AVD"
    elif BOOT_AVD=$(next_boot_avd "$adb_bin"); then
        BOOT_ARGS+=(-e "$BOOT_AVD")
        record_last_avd "$BOOT_AVD"
    else
        BOOT_AVD=""
    fi
}

# Blocks until an emulator is up, booting the next rotating AVD when none is running; prints its
# serial. Returns 1 when the boot fails. [log] receives emulator-tests.sh's boot output.
ensure_emulator() {
    local adb_bin="$1" log="${2:-/dev/null}" serial
    serial=$(running_emulator "$adb_bin")
    if [ -n "$serial" ]; then
        echo "$serial"
        return 0
    fi
    pick_boot_avd "$adb_bin"
    echo "No emulator running — booting ${BOOT_AVD:-the default} (log: $log)" >&2
    if ! "$EMULATOR_BOOT_SCRIPT" "${BOOT_ARGS[@]}" > "$log" 2>&1; then
        echo "Emulator boot failed (log: $log)" >&2
        return 1
    fi
    serial=$(running_emulator "$adb_bin")
    [ -n "$serial" ] || { echo "Emulator boot reported success but no emulator is in state device" >&2; return 1; }
    echo "$serial"
}
