#!/usr/bin/env bash
# Shows GitHub-side usage signals for the project: apt-repo release-asset download counts and
# repository traffic (clones, views, referrers, popular pages).
#
# Usage: scripts/github-usage.sh [-v|--verbose] [--record]
#   default   four-line summary
#   -v        full breakdown: per-version debs, every index asset, daily traffic, popular pages
#   --record  also append a snapshot to $GITHUB_USAGE_LOG
#             (default ~/.local/share/weather-widget/github-usage.tsv). GitHub keeps traffic for
#             only 14 days, and apt-repo-publish.sh --clobber resets the index-asset counters,
#             so recording a snapshot is the only way to keep history.
#
# How to read it (see docs/APT_REPO.md "Usage signals"):
#   - .deb downloads = real apt installs/upgrades. Each version is a new asset, so the counts are cumulative.
#   - InRelease hits = `apt update` runs (or crawlers) since the last publish.
#   - Traffic needs push access to the repo, and clones are mostly bots.
set -euo pipefail

GH_REPO="DanCard/weather-widget"
TAG=apt
LOG="${GITHUB_USAGE_LOG:-$HOME/.local/share/weather-widget/github-usage.tsv}"
RECORD=false
VERBOSE=false
for arg in "$@"; do
    case "$arg" in
        --record) RECORD=true ;;
        -v|--verbose) VERBOSE=true ;;
        *) echo "Usage: $0 [-v|--verbose] [--record]" >&2; exit 2 ;;
    esac
done

command -v gh >/dev/null || { echo "ERROR: gh CLI not found" >&2; exit 1; }
command -v jq >/dev/null || { echo "ERROR: jq not found" >&2; exit 1; }

assets_json="$(gh api "repos/$GH_REPO/releases/tags/$TAG")"
deb_total="$(jq '[.assets[] | select(.name | endswith(".deb")) | .download_count] | add // 0' <<<"$assets_json")"

traffic() { gh api "repos/$GH_REPO/traffic/$1" 2>/dev/null || echo "null"; }
clones="$(traffic clones)"
views="$(traffic views)"
referrers="$(traffic popular/referrers)"
paths="$(traffic popular/paths)"

if ! $VERBOSE; then
    jq -r '
      (.assets | map(select(.name | endswith(".deb"))) | max_by(.created_at)) as $latest
      | "Desktop installs:  \([.assets[] | select(.name | endswith(".deb")) | .download_count] | add // 0) .deb downloads ever (latest \($latest.name | capture("_(?<v>[^_]+)_amd64").v): \($latest.download_count))"' <<<"$assets_json"
    jq -r '
      (.assets | map({key: .name, value: .}) | from_entries) as $a
      | "apt update:        \($a.InRelease.download_count) InRelease, \($a["Packages.gz"].download_count) Packages.gz since publish \($a.InRelease.updated_at[0:10])"' <<<"$assets_json"
    if [[ "$clones" == "null" ]]; then
        echo "Repo (14 days):    traffic unavailable (needs push access)"
    else
        printf "Repo (14 days):    %s views (%s unique), %s clones (%s unique, mostly bots)\n" \
            "$(jq .count <<<"$views")" "$(jq .uniques <<<"$views")" "$(jq .count <<<"$clones")" "$(jq .uniques <<<"$clones")"
        jq -r '"Referrers:         " + (if length == 0 then "none" else map("\(.referrer) \(.count)") | join(", ") end)' <<<"$referrers"
    fi
else
    echo "== Desktop .deb downloads (cumulative, per version) =="
    echo "$assets_json" | jq -r '
      .assets | map(select(.name | endswith(".deb"))) | sort_by(.created_at) | .[]
      | [.download_count, .created_at[0:10], .name] | @tsv' \
      | awk -F'\t' '{printf "  %6d  %s  %s\n", $1, $2, $3}'
    echo "  ------"
    printf "  %6d  total\n\n" "$deb_total"

    echo "== apt index fetches (reset at each publish) =="
    echo "$assets_json" | jq -r '
      .assets | map(select(.name | endswith(".deb") | not)) | sort_by(.name) | .[]
      | [.download_count, .updated_at, .name] | @tsv' \
      | awk -F'\t' '{printf "  %6d  since %s  %s\n", $1, $2, $3}'
    echo

    if [[ "$clones" == "null" ]]; then
        echo "== Repo traffic: unavailable (needs push access to $GH_REPO) =="
    else
        echo "== Repo traffic, last 14 days (total / unique) =="
        printf "  clones  %5s / %s\n" "$(jq .count <<<"$clones")" "$(jq .uniques <<<"$clones")"
        printf "  views   %5s / %s\n\n" "$(jq .count <<<"$views")" "$(jq .uniques <<<"$views")"

        echo "== Daily (date: clones total/unique, views total/unique) =="
        jq -rn --argjson c "$clones" --argjson v "$views" '
          ([$c.clones[] | {key: .timestamp[0:10], value: {c: .count, cu: .uniques}}] | from_entries) as $cm
          | ([$v.views[] | {key: .timestamp[0:10], value: {v: .count, vu: .uniques}}] | from_entries) as $vm
          | (($cm | keys) + ($vm | keys) | unique)[] as $d
          | "  \($d): clones \($cm[$d].c // 0)/\($cm[$d].cu // 0)   views \($vm[$d].v // 0)/\($vm[$d].vu // 0)"'
        echo

        echo "== Referrers (14 days: total / unique) =="
        jq -r 'if length == 0 then "  (none)" else .[] | "  \(.count) / \(.uniques)  \(.referrer)" end' <<<"$referrers"
        echo
        echo "== Popular pages (14 days: total / unique) =="
        jq -r 'if length == 0 then "  (none)" else .[] | "  \(.count) / \(.uniques)  \(.path)" end' <<<"$paths"
    fi
fi

if $RECORD; then
    mkdir -p "$(dirname "$LOG")"
    [[ -f "$LOG" ]] || printf "recorded_at\tdeb_total\tinrelease\tinrelease_since\tclones14\tclone_uniques14\tviews14\tview_uniques14\n" > "$LOG"
    inrel="$(echo "$assets_json" | jq -r '.assets[] | select(.name == "InRelease") | "\(.download_count)\t\(.updated_at)"')"
    c14="$(jq -r 'if . == null then "\t" else "\(.count)\t\(.uniques)" end' <<<"$clones")"
    v14="$(jq -r 'if . == null then "\t" else "\(.count)\t\(.uniques)" end' <<<"$views")"
    printf "%s\t%s\t%s\t%s\t%s\n" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$deb_total" "$inrel" "$c14" "$v14" >> "$LOG"
    echo "Recorded snapshot -> $LOG"
fi
