# Airglow

Simple AirPlay receiver for Android TV / Google TV. Runs in the background, so the TV is always in the iPhone's list. No ads, accounts or tracking.

- Screen mirroring with sound, up to 1080p60, decoded by the TV's video chip
- Music, with song name and artwork
- Videos handed over by address from the AirPlay button in apps; the TV plays them itself. Control them from the phone or the TV remote (OK pauses, left/right skip 10 s)
- Opens by itself when a phone connects, closes when it leaves; the newest phone wins
- Lost sound packets are asked for again, so Wi-Fi hiccups don't cause gaps
- Change the name iPhones show, and turn video hand-off on or off, in the app

## Install

Android 13 or newer. Needs JDK 17 and Android SDK 35 to build.

```sh
./gradlew assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
adb shell appops set tv.airglow SYSTEM_ALERT_WINDOW allow   # lets it open by itself
adb shell am start -n tv.airglow/.MainActivity
```

## Limits

- Protected video (Netflix, Prime Video, Apple TV+) can't be mirrored or handed over
- No PIN: any phone on the home network can connect
- If an app goes blank while mirroring, turn off "Videos from apps"

## Testing

`./gradlew testDebugUnitTest`. `Sender` (mirroring, sound) and `Caster` (video hand-off) in `app/src/test` act as a phone and can also stream to a real TV from a computer.

## Credits

Pairing and encryption in `vendor/` are from [java-airplay](https://github.com/serezhka/java-airplay) (MIT), as is the handshake data in the test sender. Video hand-off follows that project's protocol work. Playback uses AndroidX Media3 (Apache 2.0). Not affiliated with Apple.
