#!/usr/bin/env bash
# Xcode build phase: makes sure the Dolby player and its own FFmpeg are inside the app.
# Copies only what Xcode has not embedded by itself.
set -euo pipefail

frameworks="${TARGET_BUILD_DIR}/${FRAMEWORKS_FOLDER_PATH}"
mkdir -p "${frameworks}"
names=(PlayerEngineKit AetherLibavcodec AetherLibavformat AetherLibavutil AetherLibswresample
    AetherLibswscale AetherLibdav1d AetherLibavfilter AetherLibzimg AetherLibzvbi)
for name in "${names[@]}"; do
    target="${frameworks}/${name}.framework"
    [[ -f "${target}/${name}" ]] && continue
    source=""
    for directory in "${BUILT_PRODUCTS_DIR}/PackageFrameworks" "${BUILT_PRODUCTS_DIR}"; do
        if [[ -f "${directory}/${name}.framework/${name}" ]]; then
            source="${directory}/${name}.framework"
            break
        fi
    done
    if [[ -z "${source}" ]]; then
        echo "error: ${name}.framework was not built" >&2
        exit 1
    fi
    rsync -a --delete --exclude Headers --exclude Modules "${source}/" "${target}/"
    if [[ "${CODE_SIGNING_ALLOWED:-NO}" == YES && -n "${EXPANDED_CODE_SIGN_IDENTITY:-}" ]]; then
        codesign --force --sign "${EXPANDED_CODE_SIGN_IDENTITY}" --timestamp=none "${target}"
    fi
    echo "Embedded ${name}.framework"
done
