# Airglow

Simple AirPlay receiver for Android TV / Google TV. Runs in the background, so the TV is always in the iPhone's list. No ads, accounts or tracking.

- Screen mirroring with sound, up to 1080p60, decoded by the TV's video chip
- Music, with song name and artwork
- Videos handed over by address from the AirPlay button in apps; the TV plays them itself. Control them from the phone or the TV remote (OK pauses, left/right skip 10 s)
- Opens by itself when a phone connects, closes when it leaves; the newest phone wins
- Lost sound packets are asked for again, so Wi-Fi hiccups don't cause gaps
- Change the name iPhones show, and turn video hand-off on or off, in the app

## Install

You install one app on the TV. AirPlay is built into iPhones, iPads and Macs, so there is nothing to install on them.

### 1. On the TV

Needs Android 13 or newer, and a computer with [adb](https://developer.android.com/tools/releases/platform-tools) on the same Wi-Fi.

1. Turn on developer options: Settings › System › About, then press OK on **Android TV OS build** seven times.
2. Go to Settings › System › Developer options › **Wireless debugging**, turn it on and choose **Pair device with pairing code**.
3. On the computer, pair with the address and code shown there, then connect with the address on the main Wireless debugging screen (the two ports are different):

   ```sh
   adb pair <tv-ip:pairing-port>
   adb connect <tv-ip:port>
   ```

4. Download [airglow.apk](https://github.com/ivx22/airglow-tv/releases/latest/download/airglow.apk), install it, let it open by itself when a phone connects, and start it:

   ```sh
   adb install -r airglow.apk
   adb shell appops set tv.airglow SYSTEM_ALERT_WINDOW allow
   adb shell am start -n tv.airglow/.MainActivity
   ```

The TV shows **Ready** and its name. You can leave the app; it keeps working in the background and is meant to start again with the TV. To rename it, choose **Change TV name**. You can turn Wireless debugging off again afterwards.

### 2. On an iPhone or iPad

On the same Wi-Fi:

- **Whole screen:** open Control Centre, tap **Screen Mirroring** and choose the TV. To stop, open it again and tap **Stop Mirroring**.
- **A video or music:** tap the AirPlay button in the app and choose the TV.

### 3. On a Mac

Open Control Centre in the menu bar, click **Screen Mirroring** and choose the TV. (Written for iPhones first; Macs haven't been tested.)

### Android phones

Android has no AirPlay, so Airglow isn't for them. Use Cast instead, which Google TV already has.

### If it doesn't work

- **The TV isn't in the list:** check both are on the same Wi-Fi (not a guest network, and no VPN on the phone), then open Airglow on the TV and see what it says.
- **It's listed, but nothing opens on the TV:** run the `appops` command above, or choose **Allow Airglow to open by itself** in the app.
- **An app goes blank while mirroring:** turn off **Videos from apps** in Airglow.
- **Black picture in Netflix, Prime Video or similar:** they block it. Use their TV apps.

### Build it yourself

JDK 17 and Android SDK 35: `./gradlew assembleRelease`

## Limits

- Protected video (Netflix, Prime Video, Apple TV+) can't be mirrored or handed over
- No PIN: any phone on the home network can connect

## Testing

`./gradlew testDebugUnitTest`. `Sender` (mirroring, sound) and `Caster` (video hand-off) in `app/src/test` act as a phone and can also stream to a real TV from a computer.

## Credits

Pairing and encryption in `vendor/` are from [java-airplay](https://github.com/serezhka/java-airplay) (MIT), as is the handshake data in the test sender. Video hand-off follows that project's protocol work. Playback uses AndroidX Media3 (Apache 2.0). Not affiliated with Apple.
