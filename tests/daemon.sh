#!/bin/bash
# The app's protocol library against the real wildos-link daemon, each in a
# container of its own on a private network: pairing, a session, packets
# both ways, files both ways, approvals and unpairing.
#   IMAGE=<image with Wild OS installed> LINK_TESTS=<wildos-link/tests> tests/daemon.sh
# Needs tools/gradle.sh :link:installDist first.
set -u
HERE=$(cd "$(dirname "$0")/.." && pwd)
IMAGE=${IMAGE:-wildos-upgrade:current}
LINK_TESTS=${LINK_TESTS:-$HOME/src/wildos-dev/packages/wildos-link/tests}
N=${NAME:-wla}
FAILS=0
W=$(mktemp -d)
cleanup() { docker rm -f $N-pc $N-phone >/dev/null 2>&1; docker network rm $N-net >/dev/null 2>&1; }
trap cleanup EXIT
cleanup
docker network create --internal $N-net >/dev/null || exit 1

pc() { docker exec $N-pc bash -c ". /tmp/env; $1"; }
link() { pc "gdbus call --session --dest org.wildos.Link --object-path /org/wildos/Link --method org.wildos.Link.$1"; }
say() { echo "$*" >&3; }
check() { if [ "$1" = 0 ]; then echo "ok   $2"; else echo "FAIL $2"; FAILS=$((FAILS + 1)); fi; }
# until_ok SECONDS COMMAND: polls, so nothing waits longer than it has to.
until_ok() { local end=$((SECONDS + $1)); shift; until "$@" >/dev/null 2>&1; do [ $SECONDS -ge $end ] && return 1; sleep 0.2; done; }
phone_says() { grep -qE -- "$1" "$W/phone.log"; }
pc_heard() { pc "grep -qE -- \"$1\" /tmp/mon.log"; }
noticed() { pc "grep -qE -- \"$1\" /tmp/fakes.log"; }

docker run -d --memory 1g --memory-swap 1g --oom-score-adj 1000 --name $N-pc --hostname pc --network $N-net -v "$LINK_TESTS":/t:ro --entrypoint sleep "$IMAGE" 600 >/dev/null
docker run -d -i --memory 2g --memory-swap 2g --oom-score-adj 1000 --name $N-phone --network $N-net -v "$HERE/link/build/install/link":/l:ro --entrypoint sleep wildos-android 600 >/dev/null
docker exec $N-pc bash -c '
    mkdir -p /tmp/h/Downloads /tmp/r; chmod 700 /tmp/r
    echo "export HOME=/tmp/h XDG_RUNTIME_DIR=/tmp/r LC_ALL=C.UTF-8 QT_FORCE_STDERR_LOGGING=1" > /tmp/env
    . /tmp/env
    echo "export DBUS_SESSION_BUS_ADDRESS=$(dbus-daemon --session --fork --print-address)" >> /tmp/env
    . /tmp/env
    mv /usr/share/dbus-1/services/org.wildos.Link.service /tmp/
    nohup python3 /t/fakes.py >/tmp/fakes.err 2>&1 &
    nohup gdbus monitor --session --dest org.wildos.Link >/tmp/mon.log 2>&1 &
    nohup /usr/libexec/wildos/wildos-link --type desktop >/tmp/link.log 2>&1 &'
until_ok 10 link "Devices"; check $? "the daemon is up"
PC=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' $N-pc)

mkfifo "$W/in"
docker exec -i $N-phone /l/bin/link /tmp/phone < "$W/in" > "$W/phone.log" 2>&1 &
exec 3> "$W/in"
until_ok 10 phone_says '^id '; check $? "the phone is up"
PHONE=$(sed -n 's/^id //p' "$W/phone.log")

link "Pair network" >/dev/null
say find
until_ok 8 phone_says "nearby pc $PC pairing=true"; check $? "the phone finds the PC with Link a device open"
say "pair $PC"
until_ok 8 pc_heard "PairingCode"; check $? "the PC shows a code"
until_ok 5 phone_says '^code '
CODE=$(sed -n 's/^code \(... ...\).*/\1/p' "$W/phone.log")
[ -n "$CODE" ] && pc_heard "PairingCode.*$CODE.*Test Android.*phone"; check $? "both show the same code ($CODE)"
P=$(pc "grep -o \"PairingCode ('[^']*'\" /tmp/mon.log | tail -1" | sed "s/.*('\([^']*\)'/\1/")
link "ConfirmPairing $P true" >/dev/null
until_ok 5 phone_says '^paired '; check $? "the phone is paired"
until_ok 10 phone_says '^connected pc'; check $? "a session opens"
link "Device $PHONE" | grep -q "'reachable': <true>.*'type': <'phone'>\|'type': <'phone'>.*'reachable': <true>"; check $? "the PC lists it as a phone in reach"

say 'send kdeconnect.battery {"currentCharge":73,"isCharging":true}'
until_ok 5 sh -c "docker exec $N-pc bash -c '. /tmp/env; gdbus call --session --dest org.wildos.Link --object-path /org/wildos/Link --method org.wildos.Link.Device $PHONE' | grep -q \"'battery': <73>\""
check $? "the PC knows the phone's battery"
say 'send kdeconnect.notification {"id":"k1","appName":"Chat","title":"Ana","text":"Dinner at 8? 🍝","requestReplyId":"k1"}'
until_ok 5 noticed "Dinner at 8"; check $? "a notification shows on the PC"
say 'send kdeconnect.sms.messages {"messages":[{"addresses":[{"address":"+441234","name":"Ben"}],"body":"On my way","date":1,"type":1,"read":false}]}'
until_ok 5 noticed "On my way"; check $? "a text shows on the PC"
link "Send $PHONE kdeconnect.findmyphone.request '{}'" >/dev/null
until_ok 5 phone_says 'kdeconnect.findmyphone.request'; check $? "Ring phone reaches the phone"
say 'send kdeconnect.clipboard {"content":"from the phone"}'
until_ok 5 pc_heard 'kdeconnect.clipboard.*from the phone'; check $? "copied text reaches the PC"

docker exec $N-phone sh -c 'head -c 40000000 /dev/urandom > /tmp/photo.jpg'
SUM=$(docker exec $N-phone sha256sum /tmp/photo.jpg | cut -d' ' -f1)
say 'sendfile kdeconnect.share.request /tmp/photo.jpg {"filename":"photo.jpg"}'
until_ok 30 pc "test -f /tmp/h/Downloads/photo.jpg"
[ "$(pc 'sha256sum /tmp/h/Downloads/photo.jpg' | cut -d' ' -f1)" = "$SUM" ]; check $? "a 40 MB file arrives whole on the PC: $(grep '^sent' "$W/phone.log")"
pc 'head -c 40000000 /dev/urandom > /tmp/h/doc.pdf'
SUM=$(pc 'sha256sum /tmp/h/doc.pdf' | cut -d' ' -f1)
docker cp -q "$HERE/tests/sendfile.py" $N-pc:/tmp/sendfile.py
pc "python3 /tmp/sendfile.py $PHONE /tmp/h/doc.pdf" >/dev/null
until_ok 30 phone_says "^payload 40000000 $SUM"; check $? "a 40 MB file arrives whole on the phone: $(grep -oE '[0-9]+ ms$' "$W/phone.log" | tail -1)"

approval() { link "RequestApproval admin 'Add a printer é' 'Changes \"cups\"' 'Printers' 20" >/dev/null; }
approval; until_ok 5 pc_heard "ApprovalFinished.*'approve'"; check $? "an approval signed by the phone is accepted"
say "approve no"; sleep 0.3; approval
until_ok 5 pc_heard "ApprovalFinished.*'deny'"; check $? "and a refusal is a refusal"

say "off notifications"
until_ok 5 sh -c "! docker exec $N-pc bash -c '. /tmp/env; gdbus call --session --dest org.wildos.Link --object-path /org/wildos/Link --method org.wildos.Link.Device $PHONE' | grep -o \"'features': <[^>]*>\" | grep -q notifications"
check $? "a switch turned off on the phone is off on the PC"

before=$(grep -c '^connected' "$W/phone.log")
pc 'pkill -x wildos-link; sleep 0.5; nohup /usr/libexec/wildos/wildos-link --type desktop >>/tmp/link.log 2>&1 &'
until_ok 40 sh -c "[ \$(grep -c '^connected' $W/phone.log) -gt $before ]"; check $? "they find each other again after the PC restarts"
say unpair
until_ok 5 sh -c "docker exec $N-pc bash -c '. /tmp/env; gdbus call --session --dest org.wildos.Link --object-path /org/wildos/Link --method org.wildos.Link.Devices' | grep -q '\[\]'"
check $? "unpairing on the phone unpairs the PC"
say quit
[ $FAILS = 0 ] || { echo "--- phone"; tail -15 "$W/phone.log" | cut -c1-300; echo "--- daemon"; pc 'tail -8 /tmp/link.log; tail -5 /tmp/mon.log' | cut -c1-300; }
echo "$FAILS failed"
exit $((FAILS > 0))
