# Wild OS Link for Android

Links an Android phone (Android 11 or newer) with a Wild OS PC, for everything in Settings > Linked devices. The two talk straight to each other on your own network, encrypted, with no account and no server.

**This is an alpha.** It passes its tests on an emulated Android 16 phone, but it has hardly been tried on real ones. Expect rough edges, and don't rely on it for anything important yet. [Tell us](https://github.com/wildorigins/wildos-android/issues) what works and what doesn't, with the phone you have.

![Wild OS Link](docs/screens.png)

## Install

1. On the phone, download the `.apk` from the [latest release](https://github.com/wildorigins/wildos-android/releases) and open it. Android asks you to allow installs from your browser the first time, and may warn that it doesn't know the app.
2. On the PC, open Settings > Linked devices and choose Link a device. The PC's network has to be marked as Home in Settings > Privacy and security > Firewall.
3. In the app, tap Link a PC, check that both show the same code and confirm on both.

Android holds back notifications and texts from apps that don't come from an app store. When that happens the app says so and takes you to the right place: App info, the three dots at the top, Allow restricted settings.

The app doesn't update by itself yet. New versions are on the releases page and install over the old one.

What works:

- Notifications show on the PC. Dismiss them, press their buttons and reply from there.
- Texts: the PC's Messages app has the conversations on your phone, with their pictures. Read, search, reply, start a new one or send a picture, all from your own number, and the PC says whether it was sent. This needs wildos-link 0.1.10; before that, new texts show on the PC and you can reply. A one-time code gets a Copy code button on the PC and stays hidden until you ask.
- See who is calling, and answer or decline. The sound stays on the phone. Hanging up from the PC needs wildos-link 0.1.9; before that, hang up on the phone.
- What you copy on the PC arrives on the phone. Sending the phone's clipboard takes a tap: Android does not let an app read it in the background.
- Send files, links and text either way. New photos can go to the PC's Pictures, and the PC's Files can open the phone's storage. Both start switched off.
- Play, pause and skip what is playing on the PC.
- Ring one from the other.
- Approve admin prompts on the PC with a fingerprint or PIN. Android asks for it as you open the request, and shows where the sensor is on your phone.
- Battery and signal on the PC.
- Away from home, over your own VPN. With Tailscale or WireGuard on both the phone and the PC, the app finds the PC through it, and says "Connected over your VPN". Nothing of ours sits in between.
- Ganger, if the PC has it: see what your coding agents are doing, answer their questions, allow an address, read the chat and the changes, try the page an agent is building, review, merge, and start new jobs. It starts switched off, under On your PC. Questions arrive as notifications with the app closed, and can be answered from the lock screen once you unlock the phone. Merging, and always allowing an address, take your fingerprint, or the screen lock on a phone without a sensor. This needs a wildos-link and a Ganger that know about it; until the PC says so, the switch isn't there.
- Your phone's screen in the phone drawer on the PC's taskbar, to use from there with the mouse and keyboard. The phone asks every time, and shows nothing until you say yes. The picture goes over your network. The mouse and keyboard go over Bluetooth, which you pair once from the drawer. The phone's screen has to be on, and apps that hide their screen, as many banks do, stay hidden. It needs wildos-link 0.1.13.

RCS chats in Google Messages stay on the phone, because Android lets no other app read them. They still show as notifications you can reply to. Android 15 and newer also hides sign-in codes that come from other apps, but not those sent by text. Turning off Enhanced notifications in Android's settings may bring them back.

Not possible from an ordinary Android app: call audio through the PC and switching the hotspot on. The phone's camera on the PC is not built.

The app never asks for Accessibility or USB debugging, which some banking apps refuse to run with. If you turned Accessibility on for an older version, Android takes it away with this one.

The protocol is based on [KDE Connect](https://kdeconnect.kde.org), and most of the messages are its own, which is why you'll see `kdeconnect.` through the code. Messages that start with `wildos.` are ours, for what KDE Connect doesn't have. Thank you to the KDE Connect team for their work.

It speaks the same protocol as Wild OS Mobile, so any PC with Linked devices can link with it.

## Build

Everything runs in Docker. The first time, build the image:

    docker build -t wildos-android tools
    tools/gradle.sh :app:assembleRelease

The app is then in `app/build/outputs/apk/release`. Without a signing key it is signed with the debug key, which is fine for trying it and no good for handing out: Android refuses an update signed with a different key. `tools/release.sh KEYSTORE ENVFILE OUT.apk` builds and signs a real release. Keep the key and a backup of it out of this repo.

## Test

    tools/gradle.sh :link:test      # the protocol by itself
    tests/daemon.sh                 # the protocol against the real wildos-link
    tools/emulator.sh start && tools/emulator.sh ready
    tests/app.py                    # the app on Android 16 against the real wildos-link
    tests/app.py --agents           # Ganger in the app, with tests/ganger.py answering for the PC
    tests/app.py --real CHECKOUT    # the same against a real Ganger, from a built checkout of it

The last three need a Wild OS image and a checkout of the Wild OS repo. `tests/app.py --daemon FOLDER` tries a changed wildos-link, and `--shots FOLDER` keeps a picture of every screen. `tests/agents.py` enrols a fingerprint on the emulator, so the prompts are Android's own. The containers have a limit on their memory and are the first to go when the PC runs out.

`tests/ganger.py` can also be used by itself: it answers wildos-link the way Ganger does, with a few made up jobs, and its first lines say what it can be told to do.

## Where things are

- `link/`: the protocol, plain Kotlin with no Android in it. `Engine.kt` keeps the sessions, `Pairing.kt` links a PC, `Tls.kt` holds each session to the key that was paired.
- `app/`: the Android side. `Link.kt` ties the engine to the service and the screens, and each integration has its own file. `Texts.kt` only reads the phone's messages; Android itself lists what is sent.
- Reaching a PC: `Addresses.kt` and `Race.kt` in `link/` decide which address to try over which network, and `Networks.kt` in `app/` knows the phone's networks.
- Ganger: `Ganger.kt`, `Alerts.kt` and `PreviewProxy.kt` in `link/` are its messages, its notifications and the way to a page on the PC. In `app/`, `Agents.kt` keeps the connection and `AgentAlerts.kt` the notifications; the screens are in `Shell.kt`, `AgentsScreen.kt`, `JobScreen.kt`, `ReviewScreen.kt`, `ControlsScreen.kt` and `Sheets.kt`. The preview's proxy listens on the phone alone and turns away any app without the secret it gives its own page.

## Licence

GPL-3.0-or-later. The Albert Sans and JetBrains Mono fonts are under the SIL Open Font License.
