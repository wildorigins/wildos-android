#!/bin/sh
# Runs Gradle in the build image: tools/gradle.sh :link:test
# The container stays up with a warm Gradle in it; tools/gradle.sh --stop-container
# ends it. CPUS limits the cores (4) and MEMORY what it may hold (4g), so a build can
# run beside other work.
set -e
cd "$(dirname "$0")/.."
NAME=wildos-android-build
if [ "$1" = --stop-container ]; then exec docker rm -f $NAME; fi
if [ -z "$(docker ps -q -f name=^$NAME$)" ]; then
    docker rm -f $NAME >/dev/null 2>&1 || true
    mkdir -p "$HOME/.cache/wildos-android/home"
    docker run -d --init --name $NAME --cpus "${CPUS:-4}" --memory "${MEMORY:-4g}" --memory-swap "${MEMORY:-4g}" --oom-score-adj 1000 --user "$(id -u):$(id -g)" \
        -e HOME=/home/build -e GRADLE_USER_HOME=/home/build/.gradle \
        -v "$HOME/.cache/wildos-android/home":/home/build -v "$PWD":/work \
        wildos-android sleep infinity >/dev/null
fi
exec docker exec $NAME gradle --console=plain --configuration-cache --parallel "$@"
