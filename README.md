<p align="center"><img src="logo/kikohop_banner.png" alt="KikoHop" width="640"></p>

# KikoHop

Browse in the official YouTube app on your Android TV, and when you select a video, KikoHop plays it in [SmartTube](https://github.com/yuliskov/SmartTube) instead. Pressing Back in SmartTube returns you to the YouTube page you left; no root is needed and neither app is modified.

## Requirements

- An Android TV / Google TV device running Android 11 or later. Tested on a Chromecast with Google TV (Android 14).
- [SmartTube](https://github.com/yuliskov/SmartTube) installed (stable or beta). Get it only from its official sources, with Downloader as well: code **`28544`** (stable, SmartTube's official code) or the direct link `https://github.com/yuliskov/SmartTube/releases/download/latest/smarttube_stable.apk`.
- The official YouTube app for TV.
- A computer with `adb`, once, for the one-time permission grants (`brew install android-platform-tools` on macOS).

## Install with Downloader

1. Install **Downloader** (by AFTVnews) from the Google Play Store on the TV.
2. Allow it to install apps: **Settings → Apps → Security & restrictions → Unknown sources → Downloader**.
3. In Downloader, enter the code **`1185877`** (short for `aftv.news/1185877`), or type this direct download link. Both always download the newest version:

   ```
   https://github.com/bouguerra-khalil/kikohop/releases/latest/download/KikoHop.apk
   ```

   Release notes and older versions: [Releases](https://github.com/bouguerra-khalil/kikohop/releases).

4. Install the APK when Downloader asks. Running the same steps again later installs an update over the existing app; your settings are kept.

You can also install from a computer: `adb install -r KikoHop.apk`.

## One-time setup

### 1. Turn on the accessibility service

Open **Settings → System → Accessibility → KikoHop redirect** and switch it on (the **Accessibility settings** button in KikoHop opens that screen). Android starts the service at every boot from then on. KikoHop only watches which app is in front; it does not read screen content.

If the switch cannot be turned on, enable it over adb instead (this keeps any other accessibility services you already use):

```bash
cur=$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')
[ "$cur" = "null" ] && cur=""
adb shell settings put secure enabled_accessibility_services "${cur:+$cur:}local.yt2st/local.yt2st.RedirectService"
adb shell settings put secure accessibility_enabled 1
```

### 2. Grant permissions from a computer

Turn on **Developer options** (Settings → System → About → press *Android TV OS build* seven times), then **USB debugging** or **Wireless debugging**, and connect with `adb connect <tv-ip>:<port>` (Wireless debugging needs `adb pair` first). Then run:

```bash
# Required for instant mode: lets KikoHop read which video YouTube opened.
adb shell pm grant local.yt2st android.permission.READ_LOGS

# Optional: lets the "Wireless debugging" button in KikoHop switch it on directly.
adb shell pm grant local.yt2st android.permission.WRITE_SECURE_SETTINGS

# Optional: needed for the "Async" resume mode (reads SmartTube's playback position).
adb shell cmd notification allow_listener local.yt2st/local.yt2st.MediaListener 0
```

These grants survive reboots and app updates. You do not need the computer again unless you reinstall from scratch.

### 3. Link the YouTube remote (optional)

In YouTube, open **Settings → Link with TV code**, then type the code in the **TV code** field in KikoHop. The link appears in YouTube as a device named **KikoHop**. It is used to:

- read YouTube's resume position (needed for the *Wait* and *Async* resume modes), and
- detect videos when log access has not been allowed yet (slower fallback).

### 4. After each reboot (Android 13 and later)

About 20 seconds after the TV starts, KikoHop opens and Android asks whether it may access all device logs. Select **Allow one-time access**; KikoHop closes by itself. Android asks again after every reboot. Without it, KikoHop falls back to the YouTube remote (if linked) and is slower; while that fallback is connected, YouTube refuses to play Shorts.

To skip this prompt for good, use self-ADB (step 5).

### 5. Self-ADB: no prompt after reboots (optional)

KikoHop can read YouTube's log through the TV's own **Wireless debugging**, the same way a computer running `adb` does. It switches Wireless debugging on by itself after each reboot, so it needs the `WRITE_SECURE_SETTINGS` grant from step 2. You pair it once:

1. On the TV, open **Settings → System → Developer options → Wireless debugging → Pair device with pairing code**. Leave the dialog on screen: on Google TV, the pairing is cancelled as soon as another app comes to the front.
2. While the dialog is showing, send the code and the port shown in it to KikoHop from a computer:

   ```bash
   adb shell am broadcast -a local.yt2st.ADB_PAIR -n local.yt2st/.SelfAdbPairReceiver --es code 123456 --ei port 41234
   ```

   The dialog closes by itself, and KikoHop appears in the paired devices list as `KikoHop@<model>`. (The **Pairing code** field in KikoHop does the same, but only on devices that keep the dialog open while another app is in front.)
3. The **Self-ADB** card in KikoHop turns green.

From then on, no prompt and no computer are needed after a reboot. Notes:
- Wireless debugging only switches on by itself on a Wi-Fi network you already allowed ("Always allow on this network").
- Android forgets a paired key after 7 days without any connection, unless **Disable adb authorization timeout** is on in Developer options. KikoHop connects at every boot, so this only matters if the TV stays off for more than a week. After that, pair again.
- To revoke access, remove `KikoHop@…` from the paired devices list.

## Settings

Open **KikoHop** from the apps list to see its status and change settings.

| Setting | What it does | Default |
|---|---|---|
| **Hop to SmartTube** | Master switch. Off leaves videos in YouTube. | On |
| **Resume from YouTube** | Where SmartTube starts the video. Press to cycle through the modes below. | Off |
| **Black screen while hopping** | Hides YouTube's player during the switch. | On |
| **Mute while hopping** | Silences YouTube's player or ad during the switch. | Off |

Resume modes:

- **Off** (instant): SmartTube opens immediately and resumes from its own saved position.
- **Wait**: waits about 2 seconds for YouTube's saved position, then opens SmartTube there. Needs the linked YouTube remote.
- **Async**: SmartTube opens immediately; if YouTube's saved position turns out to be 30 seconds or more away from where SmartTube started, a pop-up asks whether to jump to YouTube's position. Needs the linked YouTube remote and the notification-listener grant above.

## Tip: faster start in SmartTube

On a 1080p TV, set SmartTube's video format to **1080p 60fps VP9** in its player settings. In our measurements this cut the time to first frame from about 4.5 s to about 3.0 s.

## How it works

YouTube for TV is a web app running in the Cobalt browser, which logs every page change:

```
I cobalt : Navigated to https://www.youtube.com/tv#/watch?v=VIDEO_ID
```

KikoHop reads that line (after the one-time log-access prompt), presses Back on YouTube so its player stops, and opens `https://www.youtube.com/watch?v=VIDEO_ID` in SmartTube, optionally with a start time. When log access is not available, it gets the video ID from YouTube's "Link with TV code" remote protocol instead.

## Limitations

- **Shorts stay in YouTube.** They do not log a video ID, and YouTube blocks them while the remote fallback is connected.
- **Pre-roll ads hide YouTube's resume point.** If YouTube starts with an ad, its position only arrives after the ad, so SmartTube uses its own saved position (or starts from 0). Videos you watch in SmartTube still resume, because SmartTube saves its own position.
- **Casting to the TV also hops.** A video cast from a phone to the YouTube TV app opens in SmartTube, which ends the cast session.
- **Suggested and autoplay videos** come from SmartTube once the video is playing there.
- **It relies on undocumented YouTube behaviour** (the Cobalt log line and the remote protocol). A YouTube update can break it; the KikoHop status screen shows which detection source is working.

## Build from source

No Gradle: `app/build.sh` runs aapt2 → javac → d8 → zipalign → apksigner. It needs a JDK and the Android command-line tools:

```bash
brew install --cask android-commandlinetools
sdkmanager "platforms;android-34" "build-tools;35.0.0"
app/build.sh            # writes app/yt2st.apk
```

`build.sh` expects the SDK under `/opt/homebrew/share/android-commandlinetools`; edit the `SDK=` line if yours is elsewhere. It signs with the keystore in `KIKOHOP_KS` (default: `.keys/kikohop.jks` in the folder that contains the repo) and the password in `KIKOHOP_KS_PASS` (default: the macOS Keychain item `kikohop-keystore`). Create your own key with `keytool -genkeypair -keystore my.jks -alias kikohop -keyalg RSA -keysize 2048 -validity 10000`. An APK signed with your key cannot update one signed with the release key; uninstall the other first.

`release.sh` builds, checks the signature and uploads `KikoHop.apk` to a GitHub release (maintainer use).

## Uninstall

```bash
adb uninstall local.yt2st
```

Or use **Settings → Apps → KikoHop → Uninstall** on the TV. If you linked the remote, also remove **KikoHop** under YouTube **Settings → Linked devices**. KikoHop changes nothing on the system partition and does not modify YouTube or SmartTube, so uninstalling restores the original behaviour.

## Disclaimer

KikoHop is an independent project. It is not affiliated with, endorsed by or sponsored by YouTube, Google or the SmartTube project. SmartTube is a separate app, licensed under MIT, at [github.com/yuliskov/SmartTube](https://github.com/yuliskov/SmartTube).

## License

[MIT](LICENSE)
