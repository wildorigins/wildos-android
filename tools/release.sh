#!/bin/sh
# The app signed with the release key: tools/release.sh KEYSTORE ENVFILE OUT.apk
# ENVFILE holds WILDOS_STORE_PASSWORD, WILDOS_KEY_PASSWORD and WILDOS_KEY_ALIAS.
# Gradle never sees the key: its debug signature is replaced here, offline.
set -e
cd "$(dirname "$0")/.."
tools/gradle.sh :app:assembleRelease
out=$(cd "$(dirname "$3")" && pwd)
docker run --rm --memory 2g --memory-swap 2g --oom-score-adj 1000 --network none -u "$(id -u):$(id -g)" --env-file "$2" -v "$1":/key.jks:ro \
    -v "$PWD/app/build/outputs/apk/release":/in:ro -v "$out":/out --entrypoint sh wildos-android -c '
    tool=$(ls -d "$ANDROID_HOME"/build-tools/*/ | sort -V | tail -1)apksigner
    "$tool" sign --ks /key.jks --ks-key-alias "$WILDOS_KEY_ALIAS" --ks-pass env:WILDOS_STORE_PASSWORD --key-pass env:WILDOS_KEY_PASSWORD \
        --v4-signing-enabled false --out "/out/'"$(basename "$3")"'" /in/app-release.apk
    "$tool" verify --print-certs "/out/'"$(basename "$3")"'" | grep SHA-256 | head -1'
