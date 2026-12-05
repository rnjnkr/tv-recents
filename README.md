# Recents

A phone-style app switcher for Android TV and Google TV. **Hold Home** on the remote, pick a recently used app with the D-pad, and you're back in it. A normal Home tap still goes Home.

![Recents switcher with an app menu open on Android TV](screenshot.png)

Captured on a Sony BRAVIA running Android TV.

Google TV has no recents screen, so switching apps normally means Home, scroll to the apps row, pick the app. Button Mapper's "Recents" action does nothing on it for the same reason: there is no system recents UI to open. This app draws its own.

## How it works

- **Tap Home:** goes Home, as usual.
- **Hold Home (about half a second):** opens a translucent bar at the bottom of the screen with up to 8 apps. Pinned apps stay at the start, followed by the most recent apps.
  - Left and right move between apps and wrap around at both ends.
  - OK opens the selected app, back where you left it if the app keeps its state.
  - Hold OK on a card to open its menu. **App info** opens the app's system info page. **Pin app** keeps up to 3 favorites in the bar. **Remove from list** hides an unpinned background app until you use it again. After **Force stop**, the app's dimmed card shows a **Stopped** badge until you reopen it. **Restart app** stops and reopens the selected app through local ADB.
  - Up focuses the setup gear. Down returns to the same card.
  - Back closes the bar (or just the menu). It also closes by itself after 10 seconds without input.
  - If you are inside an app, focus starts on the previous app, so "hold Home, OK" flips between your last two apps.

The hold replaces Google TV's own long-press Home panel (settings, profiles, inputs), which is still reachable from the gear icon on the home screen.

## Install

1. Download the APK from [Releases](https://github.com/rnjnkr/tv-recents/releases) and sideload it with `adb install -r <downloaded-apk>`. The launcher and Accessibility entry are both named **Recents**.
2. On the TV, open **Settings → Accessibility** and turn on **Recents**. The app's own screen has a shortcut for this.
3. For **Force stop**, the TV needs ADB debugging enabled with a TCP listener on port `5555`. Open Recents and choose **Enable Force stop** to see its key fingerprint, then select **Connect to local ADB**. If Android prompts with a matching fingerprint, select **Always allow from this computer**, then **Allow**. Recents verifies the saved approval before enabling the menu action.

Force stop and Restart app are optional. In setup, **Test ADB** shows the key fingerprint; select **Connect to local ADB** to verify the connection. **Turn off** disables these actions in Recents; it does not turn off the TV's debugging listener or revoke Android's saved key approval.

## Privacy

Recent apps, pins, and the optional ADB identity stay on the TV. The private key is kept in the app's private, non-backed-up storage; recent history and ADB settings are excluded from backup and device transfer. Recents uses the Android internet permission to connect to `127.0.0.1:5555` for local ADB. It has no analytics or account login. The About screen contains public GitHub links that open externally when selected.

## Limits

- **"Open apps" is approximated.** Android doesn't let an app list what is running, so the bar shows the apps you used recently, most recent first.
- **The Home key must reach the app.** It works on a Sony BRAVIA (Android 12). Other accessibility services that grab the Home key, such as Button Mapper, can take it before this app sees it. Turn those off if the hold does nothing.
- **Resuming** depends on the target app keeping its task; some apps cold-start.
- Needs Android 9 (API 28) or newer.

Force stop and reconnecting with saved ADB approval were tested on a BRAVIA running Android 12. **App info** remains available when ADB is off.

## Build from source

Requires JDK 17+ and the Android SDK (set `sdk.dir` in `local.properties`).

```
./gradlew testDebugUnitTest assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Install it with `adb install -r app/build/outputs/apk/debug/app-debug.apk`. If more than one device is connected, add `-s <device-serial>` immediately after `adb`. Run `./gradlew lintDebug` for Android lint checks.

To make a signed release APK, run `scripts/sign-release.sh`. For a prompt-free run, do the one-time `scripts/setup-signing.sh` first: it copies your keystore into `keystore/` and saves its password in `keystore.properties`. Both are git-ignored and must never be committed, because anyone with the key can sign APKs as this app. Without them the script uses `~/keystores/`, creates a key on first run and asks for the password. Back that key up.

Debug builds include a shell-only broadcast hook for simulating a Home hold without a physical remote; its action is defined in `RecentsService.kt`. The hook requires the `DUMP` permission and is disabled in release builds. Ordinary `adb shell input` key events bypass accessibility key filtering.

## License

[MIT](LICENSE)
