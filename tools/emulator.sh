#!/bin/sh
# A phone to test on, without a window: tools/emulator.sh start | stop
# It stays up between tests. adb in it: docker exec wildos-android-phone adb ...
NAME=wildos-android-phone
case "$1" in
stop) docker rm -f $NAME >/dev/null ;;
start)
    [ -n "$(docker ps -q -f name=^$NAME$)" ] && exit 0
    docker rm -f $NAME >/dev/null 2>&1
    docker run -d --init --name $NAME --device /dev/kvm --cpus 4 --memory 6g --memory-swap 6g --oom-score-adj 1000 --shm-size 1g --sysctl net.ipv6.conf.all.disable_ipv6=0 wildos-android sleep infinity >/dev/null
    docker exec $NAME sh -c 'echo no | avdmanager create avd -n phone -k "system-images;android-36;google_apis;x86_64" -d pixel_6 >/dev/null 2>&1; echo "hw.keyboard=yes" >> ~/.android/avd/phone.avd/config.ini'
    docker exec -d $NAME sh -c 'emulator -avd phone -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect -memory 3072 -cores 4 > /tmp/emulator.log 2>&1'
    ;;
ready)
    docker exec $NAME timeout "${2:-50}" sh -c 'until [ "$(adb shell getprop sys.boot_completed 2>/dev/null)" = 1 ]; do pgrep -f qemu-system >/dev/null || { tail -3 /tmp/emulator.log; exit 1; }; sleep 1; done; adb shell settings put global window_animation_scale 0; adb shell settings put global transition_animation_scale 0; adb shell settings put global animator_duration_scale 0; adb shell svc bluetooth disable; echo booted' ;;
esac
