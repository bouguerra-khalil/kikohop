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

Open **Settings → System → Accessibility → KikoHop redirect** and switch it on (the **Accessibility settings** button in KikoHop opens that screen). Android starts the service at every boot from then on. KikoHop normally only watches which app is in front; it does not read screen content. The one exception is the pairing-code grab below, which you start yourself.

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

# Optional: needed for "When video ends: Return" (reads SmartTube's playback state).
adb shell cmd notification allow_listener local.yt2st/local.yt2st.MediaListener 0
```

These grants survive reboots and app updates. You do not need the computer again unless you reinstall from scratch.

### 3. Link the YouTube remote (optional)

In YouTube, open **Settings → Link with TV code**, then type the code in the **TV code** field in KikoHop. The link appears in YouTube as a device named **KikoHop**. It is used to:

- read YouTube's resume position (needed for the *Wait* resume mode), and
- detect videos when log access has not been allowed yet (slower fallback).

### Pairing code from Settings (long-press "Wireless debugging")

Long-press OK on the **Wireless debugging** row in KikoHop (a short press works as before). KikoHop switches wireless debugging on (if it was granted `WRITE_SECURE_SETTINGS`), opens **Developer options**, selects **Wireless debugging → Pair device with pairing code** for you, reads the 6-digit code and the IP address and port shown there, and pairs its own adb client with the TV. When it is done, KikoHop comes back to the front and shows **Paired ✓** under the row. If the automatic clicks do not reach the pairing screen, open it yourself within 2 minutes; KikoHop still reads the code. Keep the pairing screen open until KikoHop comes back: the TV stops accepting the code as soon as that screen is left, and it shows a new code each time it is opened.

Why KikoHop's accessibility service may read screen content: Android only lets an accessibility service read text on screen if it declares this up front; Android shows KikoHop's explanation of it in its accessibility settings. KikoHop uses it only for this grab. It reads nothing until you long-press the row, then for at most 2 minutes it reads only windows of the Settings app, and then it goes back to watching which app is in front. The code is handed to the pairing step and is not logged or saved.

### 4. After each reboot (Android 13 and later)

About 20 seconds after the TV starts, KikoHop opens and Android asks whether it may access all device logs. Select **Allow one-time access**; KikoHop closes by itself. Android asks again after every reboot. Without it, KikoHop falls back to the YouTube remote (if linked) and is slower; while that fallback is connected, YouTube refuses to play Shorts.

If log access is lost later (or you skipped the prompt), KikoHop retries on its own three times over about three and a half minutes. Android only shows its prompt while KikoHop is on screen, so on Android 13 and later these retries mostly wait for another log source to come back. If that does not happen, KikoHop opens its screen again so the prompt can appear, with a banner saying it is in slow mode. It never does this in the middle of a video: it waits until you are on the home screen or browsing in YouTube (for example after you leave SmartTube). If you ignore the prompt, KikoHop waits 30 minutes before trying again, and stops after three prompts until log access is back. The **Video detection** card shows what it is doing, and you can press the banner at any time to ask for the prompt yourself.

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

Open **KikoHop** from the apps list to see its status and change settings. The **Hops** card counts hops today (reset at midnight) and in total, plus "ads skipped (est.)": one per hop, an estimate rather than a count of ads YouTube would really have shown.

| Setting | What it does | Default |
|---|---|---|
| **Hop to SmartTube** | Master switch. Off leaves videos in YouTube. | On |
| **Resume from YouTube** | Where SmartTube starts the video. Press to switch between the modes below. | Off |
| **When video ends** | What happens when a video KikoHop opened in SmartTube finishes. Press to cycle through the modes below. | Off |
| **Keep playlists** | When you start a video from a playlist or a mix, KikoHop adds the next videos of that list to SmartTube's queue, so SmartTube plays them in order. See [Playlists](#playlists). | On |
| **Casting from phone** | What happens to a video cast from the YouTube phone app to the TV. Press to cycle through the modes below. See [Casting from a phone](#casting-from-a-phone). | Hop |
| **Pre-warm SmartTube** | Starts SmartTube's app process in the background about 12 seconds after boot, and again when you open YouTube (at most every 10 minutes), so the first hop does not wait for SmartTube to cold-start. Nothing is shown on screen. | On |
| **Black screen while hopping** | Hides YouTube's player during the switch. | On |
| **Mute while hopping** | Silences YouTube's player or ad during the switch. | Off |

Resume modes:

- **Off** (instant): SmartTube opens immediately and resumes from its own saved position.
- **Wait**: waits about 2 seconds for YouTube's saved position, then opens SmartTube there. Needs the linked YouTube remote.

When video ends:

- **Off**: KikoHop does nothing; SmartTube's own end-of-video setting decides what happens.
- **Return**: when the video finishes, KikoHop presses Back in SmartTube so you land on the YouTube page you came from (if SmartTube is still in front after two presses, it opens YouTube instead). This also applies when SmartTube jumps to its next video at the end. Only videos that KikoHop opened are followed; if you pick another video inside SmartTube, KikoHop leaves it alone. Needs the notification-listener grant above.
- **Autoplay**: KikoHop stays out of the way so SmartTube can continue with its next video. Whether it does depends on SmartTube's own end-of-video setting.

Casting from phone:

- **Hop**: cast videos open in SmartTube like any other video. The cast session on the phone ends.
- **Keep in YouTube**: cast videos stay in YouTube's player, so the phone keeps control (pause, seek, queue). Videos you pick with the TV remote still hop.
- **Hop with queue**: cast videos open in SmartTube, and the rest of the phone's queue is added to SmartTube's queue. The cast session on the phone ends.

### Playlists

SmartTube cannot open a video inside a playlist from another app: when a link contains a playlist, SmartTube shows the playlist's video grid and does not play the video. So KikoHop opens the video as usual, reads the next videos of the list from YouTube, and adds them to SmartTube's queue (SmartTube's `add_to_queue` link option). SmartTube then plays them after the current video, before its own suggestions; they also appear in SmartTube's **Playback queue**.

- Works for public playlists, albums, channel uploads and mixes (up to 25 videos after the current one).
- Not for private lists (Watch later, Liked videos, private playlists): KikoHop reads lists without your account.
- Needs SmartTube 32.70 or later, and the notification-listener grant from step 2 (KikoHop waits until SmartTube's player shows the video before adding to the queue; without a player SmartTube would open the queued video instead).
- While KikoHop adds the videos, the loading screen stays up about a second longer. You may see "Added to playback queue" messages from SmartTube.
- With **When video ends: Return**, KikoHop returns to YouTube after the last queued video instead of after the first one.

### Casting from a phone

KikoHop tells a cast apart from a remote selection with the linked YouTube remote (step 3; required for **Keep in YouTube** and **Hop with queue**). When YouTube opens a video, KikoHop connects for a moment and looks at YouTube's list of connected devices: a phone that is casting appears there. If another device besides KikoHop is connected, the video counts as cast.

- This check adds about 0.5–1.5 s to every hop while either mode is selected. **Hop** (the default) adds nothing.
- A phone that stays connected after casting makes videos you pick with the TV remote count as cast too, until you disconnect it on the phone (cast icon → Disconnect). Other apps that stay connected as a YouTube remote (for example iSponsorBlockTV) have the same effect.
- If YouTube does not answer within 3 s, KikoHop hops as usual.
- **Hop with queue** uses the queue that YouTube reports for the cast (or the cast's playlist). Changes you make to the queue on the phone afterwards are not followed. To keep control from the phone *and* play in SmartTube, link the phone with SmartTube itself (SmartTube's own "Link with TV code"), which is a separate feature of SmartTube.

## Updates

KikoHop checks for a new release on GitHub about a minute after the TV starts and then at most every 12 hours. You can also press **Check for updates** on its screen. When a newer version exists, the screen shows **Update to X available — Install** (and a gold **Update** button at the top). KikoHop never interrupts what you are watching for this; it only adds a line to the recent activity.

Pressing **Install** downloads `KikoHop.apk` from the latest release, checks that it is KikoHop, that it is not older than the installed version, and that it is signed with the same key as the installed app (it refuses anything else), and then hands it to Android's installer. Your settings and permissions are kept.

The first time, Android asks you to allow KikoHop to install apps: switch KikoHop on under **Install unknown apps** (on Google TV: **Settings → Apps → Security & restrictions → Unknown sources**) and press Back; the install then continues. Depending on the Android version, Android may also ask you to confirm the update. After the update, KikoHop restarts and, on Android 13 and later, asks for log access again as after a reboot.

You can also allow it from a computer: `adb shell appops set local.yt2st REQUEST_INSTALL_PACKAGES allow`.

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
- **Casting to the TV hops by default.** A video cast from a phone to the YouTube TV app opens in SmartTube, which ends the cast session. Set **Casting from phone** to *Keep in YouTube* to leave casts alone.
- **Suggested and autoplay videos** come from SmartTube once the video is playing there (after the queued playlist videos, with **Keep playlists**).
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
