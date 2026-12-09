#!/usr/bin/env bash
# Pre-install the API35 image or Android Emulator package with bounded retries
# for truncated SDK downloads. A package receipt must exist before tests start.
set -euo pipefail

: "${ANDROID_HOME:?Missing Android SDK root}"
[[ "$ANDROID_HOME" = /* && "$ANDROID_HOME" != / ]] || {
    echo "CHUNKS_ANDROID_IMAGE: unsafe SDK root" >&2
    exit 2
}
sdkmanager="${CHUNKS_SDKMANAGER:-$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager}"
case "${1:-api35-image}" in
    api35-image)
        package="system-images;android-35;google_apis;x86_64"
        install_dir="$ANDROID_HOME/system-images/android-35/google_apis/x86_64"
        ;;
    emulator)
        package="emulator"
        install_dir="$ANDROID_HOME/emulator"
        ;;
    *)
        echo "CHUNKS_ANDROID_IMAGE: unsupported SDK package" >&2
        exit 2
        ;;
esac

package_ready() {
    [[ -f "$install_dir/package.xml" ]] &&
        [[ "$package" != emulator || -x "$install_dir/emulator" ]]
}

if [[ "$package" != emulator ]] && package_ready; then
    echo "CHUNKS_ANDROID_IMAGE: pinned image already installed"
    exit 0
fi

for attempt in 1 2 3; do
    echo "CHUNKS_ANDROID_IMAGE: installing $package (attempt $attempt/3)" >&2
    # A failed download must not be treated as installed merely because the
    # SDK manager returned success; the exact pinned package must exist.
    if printf 'y\n' | timeout "${CHUNKS_SDK_TIMEOUT:-240s}" "$sdkmanager" \
        --channel=0 --install "$package" && package_ready; then
        echo "CHUNKS_ANDROID_IMAGE: package.xml verified, attempt=$attempt"
        exit 0
    fi
    if (( attempt < 3 )); then
        if ! package_ready; then
            echo "CHUNKS_ANDROID_IMAGE: removing incomplete $package installation" >&2
            rm -rf -- "$install_dir"
        fi
        sleep "${CHUNKS_SDK_RETRY_DELAY:-3}"
    fi
done

echo "::error::Android SDK package $package unavailable after 3 bounded attempts" >&2
exit 1
