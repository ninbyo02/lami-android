#!/usr/bin/env bash
set -euo pipefail

if (( $# == 0 )); then
    echo "Usage: $0 ADB [ADB_OPTIONS...]" >&2
    exit 2
fi

if [[ ${LAMI_ALLOW_FOREGROUND_DEVICE_TEST:-0} == 1 ]]; then
    exit 0
fi

if ! activities=$("$@" shell dumpsys activity activities); then
    echo "Could not check whether LAMI is in use on the Android device." >&2
    exit 1
fi

if grep -Eq '^[[:space:]]*(topResumedActivity|mResumedActivity)[[:space:]:=].*[[:space:]]io\.github\.ninbyo02\.lami/' <<< "$activities"; then
    echo "LAMI is open on the Android device. Return to the home screen before installing or testing." >&2
    echo "Set LAMI_ALLOW_FOREGROUND_DEVICE_TEST=1 only if you intend to close the running app." >&2
    exit 1
fi
