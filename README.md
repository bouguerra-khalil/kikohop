<p align="center"><img src="logo/kikohop_banner.png" alt="KikoHop" width="640"></p>

# KikoHop

Browse in the official YouTube app on your Android TV, and when you select a video, KikoHop plays it in [SmartTube](https://github.com/yuliskov/SmartTube) instead. Pressing Back in SmartTube returns you to the YouTube page you left; no root is needed and neither app is modified.

## Requirements

- An Android TV / Google TV device running Android 11 or later. Tested on a Chromecast with Google TV (Android 14).
- [SmartTube](https://github.com/yuliskov/SmartTube) installed (stable or beta). Get it only from its official sources, with Downloader as well: code **`28544`** (stable, SmartTube's official code) or the direct link `https://github.com/yuliskov/SmartTube/releases/download/latest/smarttube_stable.apk`.
- The official YouTube app for TV.
- No computer: KikoHop's setup screen walks you through everything with the remote. (A computer is only needed if Android greys out the accessibility switch; see [Restricted setting](#restricted-setting).)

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

## One-time setup (no computer needed)

Open **KikoHop** from the apps list. The first time, it opens **Set up KikoHop**: a checklist where each step turns green once it is done, with one button per step. You can open it again later with **Setup** on the main KikoHop screen.

1. **Accessibility service.** Press **Open settings**, select **KikoHop redirect** and switch it on. Android then starts KikoHop at every boot. KikoHop normally only watches which app is in front and does not read screen content. The one exception is reading the pairing code in step 4, which you start yourself. If the switch is greyed out, see [Restricted setting](#restricted-setting).
2. **Developer options.** Press **Open About**, select **Android TV OS build** and press OK seven times (Settings → System → About).
3. **Wireless debugging.** Press **Open Developer options** and switch on **Wireless debugging**. If the TV asks, choose **Always allow on this network**. After a restart, KikoHop can only switch wireless debugging back on by itself on a network you allowed.
4. **Pair KikoHop.** Press **Pair**. KikoHop opens **Wireless debugging → Pair device with pairing code**, reads the 6-digit code and pairs its own adb client with the TV. It then shows up in the paired devices list as `KikoHop@<model>`. Don't press anything until KikoHop comes back to the front (about 10 seconds): the TV cancels pairing as soon as another screen comes to the front, and it shows a new code each time the pairing screen opens. If the automatic clicks do not reach the pairing screen, open it yourself within 2 minutes; KikoHop still reads the code. Long-pressing OK on the **Wireless debugging** row of the main screen starts the same pairing.
5. **Permissions.** Once it is paired, KikoHop grants itself, over its own wireless-debugging connection, the permissions that used to need a computer:
   - `READ_LOGS`: read which video YouTube opened (instant mode);
   - `WRITE_SECURE_SETTINGS`: switch wireless debugging back on after a restart;
   - notification access for KikoHop's media listener: read SmartTube's playback state (needed for *When video ends: Return*).

   KikoHop restarts for a moment after it gets `READ_LOGS`; this is how Android applies that permission. Each time KikoHop connects (for example after a reboot), it checks these permissions again and grants any that are missing. Each grant adds one line to the recent activity.
6. **YouTube remote (optional).** In YouTube, open **Settings → Link with TV code**, type the code in KikoHop and press **Link**. The link appears in YouTube as a device named **KikoHop**. KikoHop uses it to read YouTube's resume position (needed for the *Wait* resume mode) and to detect videos when no log source is available (a slower fallback).

Press **Finish**. From then on, no prompt and no computer are needed after a reboot: KikoHop switches wireless debugging on, connects to it and reads YouTube's log as the adb shell user.

Why KikoHop's accessibility service may read screen content: Android only lets an accessibility service read text on screen if the service declares this up front, and Android shows KikoHop's explanation in its accessibility settings. KikoHop uses this only to read the pairing code. It reads nothing until you press **Pair** (or long-press the row). It then reads only windows of the Settings app, for at most 2 minutes, and goes back to watching which app is in front. The code goes to the pairing step and is not logged or saved.

Notes on the wireless-debugging pairing:
- Wireless debugging only switches back on by itself on a Wi-Fi network you already allowed (**Always allow on this network**).
- Android forgets a paired key after 7 days without any connection, unless **Disable adb authorization timeout** is on in Developer options. KikoHop connects at every boot, so this only matters if the TV stays off for more than a week. After that, pair again (step 4).
- To revoke access, remove `KikoHop@…` from the paired devices list.

### Restricted setting

On Android 13 and later, Android can block the accessibility switch for apps installed outside the Play Store: it is greyed out and says *Controlled by restricted setting*. Look under **Settings → Apps → KikoHop** for an option that allows restricted settings. If your TV has no such option, you need a computer once (see below): run `adb shell appops set local.yt2st ACCESS_RESTRICTED_SETTINGS allow`, or switch the service on with the adb commands below.

### Without pairing: log-access prompt after each reboot (Android 13 and later)

If KikoHop is not paired with wireless debugging, it reads YouTube's log with Android's own permission prompt instead. About 20 seconds after the TV starts, KikoHop opens and Android asks whether it may access all device logs. Select **Allow one-time access**; KikoHop closes by itself. Android asks again after every reboot. Without it, KikoHop falls back to the YouTube remote (if linked) and is slower; while that fallback is connected, YouTube refuses to play Shorts.

If log access is lost later (or you skipped the prompt), KikoHop retries on its own three times over about three and a half minutes. Android only shows its prompt while KikoHop is on screen, so on Android 13 and later these retries mostly wait for another log source to come back. If that does not happen, KikoHop opens its screen again so the prompt can appear, with a banner saying it is in slow mode. It never does this in the middle of a video: it waits until you are on the home screen or browsing in YouTube (for example after you leave SmartTube). If you ignore the prompt, KikoHop waits 30 minutes before trying again, and stops after three prompts until log access is back. The **Video detection** card shows what it is doing, and you can press the banner at any time to ask for the prompt yourself.

### Advanced: setup from a computer

Everything above can also be done with `adb` from a computer (`brew install android-platform-tools` on macOS). Turn on **Developer options** and **USB debugging** or **Wireless debugging**, and connect with `adb connect <tv-ip>:<port>` (Wireless debugging needs `adb pair` first).

Switch the accessibility service on (this keeps any other accessibility services you already use):

```bash
cur=$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')
[ "$cur" = "null" ] && cur=""
adb shell settings put secure enabled_accessibility_services "${cur:+$cur:}local.yt2st/local.yt2st.RedirectService"
adb shell settings put secure accessibility_enabled 1
```

Grant the permissions (the same ones KikoHop grants itself in step 5):

```bash
adb shell pm grant local.yt2st android.permission.READ_LOGS
adb shell pm grant local.yt2st android.permission.WRITE_SECURE_SETTINGS
adb shell cmd notification allow_listener local.yt2st/local.yt2st.MediaListener 0
```

These grants survive reboots and app updates.

Pair KikoHop's own adb client without the automatic code reading: on the TV, open **Settings → System → Developer options → Wireless debugging → Pair device with pairing code** and leave that screen open. Then send the code and port it shows:

```bash
adb shell am broadcast -a local.yt2st.ADB_PAIR -n local.yt2st/.SelfAdbPairReceiver --es code 123456 --ei port 41234
```

The pairing screen closes by itself, and the **Self-ADB** card in KikoHop turns green. (The **Pairing code** field in KikoHop does the same, but only on devices that keep the pairing screen open while another app is in front; Google TV does not.)

## Settings

Open **KikoHop** from the apps list to see its status and change settings. The **Stats** card shows:

- **Hops today** (reset at local midnight) and **all time**, with a bar chart of the last 7 days.
- **Ads avoided**, an estimate of the ad time you didn't sit through: about 60 s per ad break. Hops checked with **Count YouTube ad breaks** count the breaks YouTube announced (0 if none); other hops count one break each.
- **Typical start**: the median time from selecting a video to SmartTube's first frame over the last 50 hops, leaving out slow starts (over 7 s, when SmartTube had been closed and starts cold); the best time is shown under it. Needs the notification-listener grant above. Each hop also adds a `speed …` line to the recent activity.
- The last hop's title, what happened at the end of the video, and how many ad breaks YouTube announced in checked videos.

| Setting | What it does | Default |
|---|---|---|
| **Hop to SmartTube** | Master switch. Off leaves videos in YouTube. | On |
| **Resume from YouTube** | Where SmartTube starts the video. Press to switch between the modes below. | Off |
| **When video ends** | What happens when a video KikoHop opened in SmartTube finishes. Press to cycle through the modes below. | Off |
| **Keep playlists** | When you start a video from a playlist or a mix, KikoHop adds the next videos of that list to SmartTube's queue, so SmartTube plays them in order. See [Playlists](#playlists). | On |
| **Casting from phone** | What happens to a video cast from the YouTube phone app to the TV. Press to cycle through the modes below. See [Casting from a phone](#casting-from-a-phone). | Hop |
| **Pre-warm SmartTube** | Starts SmartTube's app process in the background about 12 seconds after boot, and again when you open YouTube (at most every 10 minutes), so the first hop does not wait for SmartTube to cold-start. Nothing is shown on screen. | On |
| **Black screen while hopping** | Hides YouTube's player during the switch. | On |
| **Show video on hopping screen** | Shows the selected video's thumbnail, title and channel on the hopping screen. KikoHop fetches them from YouTube (`i.ytimg.com` and YouTube's public oEmbed endpoint); the screen never waits for them. Off shows the plain KikoHop logo screen. | On |
| **Mute while hopping** | Silences YouTube's player or ad during the switch. | Off |
| **Count YouTube ad breaks** | About 8 seconds after each hop, asks YouTube which ad breaks the video announces and adds them to the Stats card. This **sends the video ID to YouTube** (the public watch page, no account, no cookies), once per video per day. | Off |

Resume modes:

- **Off** (instant): SmartTube opens immediately and resumes from its own saved position.
- **Wait**: waits about 2 seconds for YouTube's saved position, then opens SmartTube there. Needs the linked YouTube remote.

Count YouTube ad breaks: without an account, YouTube only announces the **pre-roll** slot of a video (one break for videos that carry ads, none for videos that don't). Mid-roll breaks are requested by YouTube's player during playback and are never visible beforehand, so the count is a lower bound of the breaks YouTube would have played, not an exact number. If the check fails (offline, consent page, bot check), the hop is listed as "not checked" and KikoHop pauses the checks for a while instead of retrying.

When video ends:

- **Off**: KikoHop does nothing; SmartTube's own end-of-video setting decides what happens.
- **Return**: when the video finishes, KikoHop presses Back in SmartTube so you land on the YouTube page you came from (if SmartTube is still in front after two presses, it opens YouTube instead). This also applies when SmartTube jumps to its next video at the end. Only videos that KikoHop opened are followed; if you pick another video inside SmartTube, KikoHop leaves it alone. Needs notification access (setup step 5).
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

KikoHop updates itself automatically; this can't be switched off. It checks GitHub for a new release about a minute after the TV starts and then every 6 hours, and installs it at a quiet moment: not while SmartTube is playing, not within 2 minutes of a hop, and not while KikoHop's own screen is open. You can also press **Check for updates** on its screen to check right away.

Before installing, KikoHop downloads `KikoHop.apk` from the latest release and checks that it is KikoHop, that it is not older than the installed version, and that it is signed with the same key as the installed app; it refuses anything else. Your settings and permissions are kept, and KikoHop restarts by itself afterwards.

Android installs the update silently once KikoHop has installed itself one time. Until then (for example right after installing with Downloader), the first update needs one-time permission: switch KikoHop on under **Install unknown apps** (on Google TV: **Settings → Apps → Security & restrictions → Unknown sources**) and press **Install** on KikoHop's screen. If Android ever asks to confirm an update, KikoHop doesn't interrupt you; it leaves the **Install** button on its screen.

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

[PolyForm Strict 1.0.0](LICENSE): you may use KikoHop and read its source for personal, non-commercial purposes; you may not redistribute it or publish modified versions. Releases 2.0–2.5 were published under the MIT License.
