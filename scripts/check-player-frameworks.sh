#!/usr/bin/env bash
# Checks a built app: mpv must use the FFmpeg inside the app, the Dolby player the one beside it.
set -euo pipefail

app="$1"
executable="${app}/$(/usr/libexec/PlistBuddy -c 'Print :CFBundleExecutable' "${app}/Info.plist")"
kit="${app}/Frameworks/PlayerEngineKit.framework/PlayerEngineKit"
fail() { echo "error: $*" >&2; exit 1; }

[[ -f "${kit}" ]] || fail "PlayerEngineKit is not in the app"
symbols="$(nm -m "${kit}" 2>/dev/null | grep ' _avcodec_open2 ' || true)"
echo "Dolby player: ${symbols}"
[[ "${symbols}" == *"(from AetherLibavcodec)"* ]] || fail "the Dolby player uses the wrong FFmpeg"
# Debug builds keep the app's code in a library beside a small starter program.
for binary in "${executable}" "${app}"/*.debug.dylib; do
    [[ -f "${binary}" ]] || continue
    imported="$(nm -m "${binary}" 2>/dev/null | grep -E '\(undefined\).*\(from AetherLib' || true)"
    [[ -z "${imported}" ]] || fail "$(basename "${binary}") uses the Dolby player's FFmpeg: ${imported}"
done

for binary in "${executable}" "${app}"/*.debug.dylib "${app}"/Frameworks/*.framework/*; do
    [[ -f "${binary}" ]] && file -b "${binary}" | grep -q Mach-O || continue
    while read -r library; do
        [[ -f "${app}/Frameworks/${library#@rpath/}" ]] || fail "$(basename "${binary}") needs ${library}"
    done < <(otool -L "${binary}" | awk '/@rpath\/(Aether|PlayerEngineKit)/ { print $1 }')
done
find "${app}" -name '*AetherEngine*.bundle' -maxdepth 4 | grep -q . || fail "the Dolby player's files are missing"
echo "Both players are linked to their own FFmpeg."
