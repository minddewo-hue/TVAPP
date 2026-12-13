# Family TV Player

A server-controlled Android TV player. The TV app is only a player: it receives
the server playlist, streams the selected video over HTTP, and plays it with the
platform player. Douyin login, search, queue management, and automatic content
discovery all run on the server.

## Architecture

- `server/` is a Node.js service that drives a local Chrome profile through CDP,
  searches Douyin, maintains the playlist, downloads videos once into its cache,
  and streams them with HTTP Range support.
- `android/app/` is a native Android TV client with no WebView and no bundled content.
  It subscribes to `/api/events` (SSE) for playlist changes, falls back to
  polling `/api/playlist` every 30 seconds, asks the server to prepare a video
  before playing, and streams `/api/video/<id>` with a custom
  `SurfaceView + MediaPlayer` player. A 512 MB local cache keeps the current
  video for replay and prefetches the next item.
- The TV search dialog sends the keyword to `POST /api/search`. The server runs
  the search and appends results to the playlist; the TV never talks to Douyin.
- Each TV has a persistent device ID. The server tracks its online state,
  playback position, watch time, model, app version, and display name. Queue
  items can be targeted to one device; untargeted items are visible to all TVs.

Playback state is tied to the device ID. The TV reports progress with
`POST /api/progress`, and when the same item is opened again the server returns
the saved position so playback resumes where it stopped. Playback state is
reported every 5 seconds and a heartbeat runs every 10 seconds, so a paused TV
still appears online. Watch time is reported separately and feeds the daily
goal and watch report. Switching to the next item keeps playing without a gap
when the prefetched file is already cached.

The smart recommendation and LLM review pipeline is implemented on the server
and managed from the admin page. It covers L1 rule filtering plus configurable
L2/L3 model review, age-profile matching, automatic next-up recommendations,
watch cooldowns and repeat avoidance, a pending-review queue, and 7-day server
cache retention. The design and configuration reference is in
`docs/SMART_RECOMMEND_DESIGN.md`.

The app integrates with Android media controls: it holds audio focus while
playing, pauses on transient or permanent focus loss and on headphone unplug,
resumes after a transient loss, and exposes play/pause/next/previous/seek
through `MediaSession` for system media keys, headset buttons, and lock-screen
controls. Uncaught crashes are written to app-private storage (latest 5) and can
be viewed and uploaded from Menu > Crash log.

## Server

Requirements: Node.js 18+ and Google Chrome. The server starts Chrome with a
persistent profile in `server/chrome-profile` and exposes CDP on port 9223.

```powershell
cd server
node server.js
```

Open `http://<server-ip>:8787/` to log in to Douyin, manage the playlist, and
configure automatic searches. The "智能推荐" card configures the child profile,
review policy, L2/L3 models, budgets, pending reviews, and cache cleanup. Each
automatic search entry has a keyword, interval in minutes, and maximum number of
new items. The server stores its config and playlist in `server/data`, cached
videos in `server/cache`, and the Chrome profile in `server/chrome-profile`.
These directories are ignored by git. LLM credentials live in `server/.env`
(`LLM_BASE_URL`, `LLM_API_KEY`, `LLM_MODEL`).

The admin page's "设备与观看" card shows each TV's online state, model, app
version, playback state, today's watch time, total watch time, and a seven-day
chart. It can rename or remove a device and configure the daily watch goal.
Queue entries have a "字幕" button that opens an SRT editor; the TV displays the
saved subtitle when that video plays.

Open `http://<server-ip>:8787/remote` on a phone for a TV remote control page:
play/pause, previous/next, +/- 10 seconds, volume, queue selection, and search
that adds results to the queue. A device selector at the top chooses the target
TV; commands, queue changes, and state are scoped to that device. The page
shows the TV's online state and current playback position.

The admin page's "内容过滤" card sets a title blacklist, a duration range in
minutes, and an option to skip already-viewed videos in automatic searches. The
rules apply to both manual search results and automatic search results; existing
queue items are left untouched.

The admin page's "媒体库" card manages local media and direct video links. Drop
raw video files into `server/media` (override with `MEDIA_DIR`) and the server
scans the folder every 15 seconds. Supported formats are MP4, M4V, MOV, MKV,
WebM, AVI, TS, M2TS, MPG, MPEG, WMV, FLV, and 3GP. Each file is added to the
queue with a `local-<hash>` ID and streamed through `/api/video/<id>`. Direct
links are added with a URL and optional title; they are downloaded into
`server/media/.downloads` and shown with download progress and error state. The
"默认搜索" card edits the keyword chips shown above the TV search history and on
the remote page.

Useful endpoints:

- `GET /api/status` - login, Chrome, queue, auto-search, and TV online status
- `GET /api/playlist` - current queue and `defaultKeywords`
- `GET /api/playlist?deviceId=...` - queue filtered for one TV
- `GET /api/events` - Server-Sent Events; emits `playlist` on queue changes
  and `command` when the remote page sends a control action
- `GET /api/tv-state` - `{ online, state, devices }` playback state per TV
- `GET /api/tv-state?deviceId=...` - playback state for one TV
- `POST /api/tv-state` - `{ id, title, position, duration, playing }` from the
  TV, keyed by `X-Device-Id`
- `POST /api/command` - `{ action, id?, value?, deviceId? }`; supports `play`, `pause`,
  `toggle`, `next`, `previous`, `seek`, `seekTo`, `volumeUp`, `volumeDown`,
  `playItem`
- `GET /api/devices` - device list with online state and model/version
- `POST /api/devices` - rename a device; `DELETE /api/devices/<id>` removes it
- `GET /api/report?deviceId=...` - today, total, seven-day watch time and
  recently watched items
- `GET /api/prepare/<id>` - download the video server-side before streaming
- `GET /api/video/<id>` - stream the cached MP4 (supports Range)
- `POST /api/progress` - `{ "id": "...", "position": 1234 }` per device
- `GET /api/subtitle/<id>` - `{ hasSubtitle, text }` for the current video
- `POST /api/subtitle` - `{ id, text }`; an empty `text` deletes the subtitle
- `POST /api/crash-report` - `{ "report": "..." }`; stored under `server/data/crash-reports`
- `GET /api/crash-reports` - latest uploaded crash reports
- `POST /api/search` - `{ "keyword": "...", "add": true }`
- `GET /api/config` and `POST /api/config` - automatic search plans, queue
  limit, content filters, `defaultKeywords`, and `mediaAutoSync`
- `POST /api/playlist/add` - `{ "id": "..." }` or `{ "url": "..." }`
- `DELETE /api/playlist/<id>` - remove one item
- `GET /api/media` - media folder, local files, and link download states
- `POST /api/media/scan` - rescan the media folder now
- `POST /api/media/links` - `{ "url": "...", "title": "..." }`; add a video link
- `POST /api/media/links/<id>` - `{ "title"?, "enabled"?, "download"? }`
- `DELETE /api/media/links/<id>` - remove a link and its downloaded file

## TV Client

Remote controls: OK/Enter plays or pauses, Left/Right seeks 5 seconds (hold to
seek repeatedly), Up/Down plays the previous or next item, Menu or Back opens
the player menu, and Search opens the keyword dialog. Seeking shows a short
badge with the direction and target time; pause and resume show a state badge.
System media keys and headset buttons use the same play/pause and next/previous
actions through `MediaSession`.

Menu > Playback speed offers 0.50x to 2.00x and is remembered across restarts.
Menu > A-B loop sets the start and end points at the current position and
replays that section until it is cleared; the range is shown in the status bar
and reset when another video starts. The custom player keeps the video's aspect
ratio, resumes after the app goes to the background, and applies the speed
through `MediaPlayer.setPlaybackParams`.

Menu > Playback settings also contains the subtitle switch. The player loads
SRT subtitles from the server and renders them over the video; the switch is
remembered across restarts.

Menu > Watch report shows today's watch time, total watch time, the last seven
days, and recently watched items. The daily goal and optional automatic pause
are configured on the server admin page.

Menu > Server settings includes the device name shown in the admin page. The
name is stored on the TV and reported to the server with the model and app
version.

The search dialog shows the server-configured default keywords above its
history list. Selecting a default keyword runs that search immediately. The
dialog also remembers the last five keywords; selecting a history entry runs
that search, and "清空历史" removes all entries. History is stored on the TV, so
it does not depend on the server.

The overlay ends with a next-up preview card showing the next item's cover and
title. It appears whenever the overlay is opened and automatically for eight
seconds during the last 30 seconds of a video longer than one minute, with a
countdown to the switch. Short clips do not trigger the automatic preview, and
the card is hidden on the last queue item.

Menu > Play queue opens a cover-and-title list of the server playlist with the
current item highlighted and viewing progress for the others. Selecting an item
plays it immediately, so the TV can switch content without typing. The server
pushes remote-control commands to the TV over SSE, so phone actions take effect
without the TV polling.

Menu > Cover wall shows the same queue as a five-column poster grid. The D-pad
moves between covers, OK plays the selected item, and the current item is marked
in amber. It is useful for browsing a long queue without reading a list.

The server address can be changed in Menu > Server settings; the default is
`http://192.168.2.53:8787`.

## Kiosk Mode

The TV client is designed to run as the only app on the TV:

- `PlayerActivity` is a HOME launcher. On the test TV it is the default home,
  so the Home key returns to the player.
- `android:lockTaskMode="always"` enters lock-task mode without a confirmation
  dialog. Home, Recents, and Back cannot leave the app. Back opens the player
  menu, and the normal menu has no exit item.
- `KioskAccessibilityService` starts the player about six seconds after boot and
  brings it back if another app is opened. Enable it once:

  ```powershell
  powershell -ExecutionPolicy Bypass -File .\tools\enable-kiosk.ps1
  ```

- The script reads the existing accessibility services and appends this app, so
  other TV accessibility services are preserved. It also sets `PlayerActivity` as
  the default home. For the test build, pass `-Package com.familytv.player.test`.
- `BootReceiver` also schedules a delayed launch after `BOOT_COMPLETED`.
- Device Owner is not available on the current Skyworth TV because the ROM does
  not declare `android.software.device_admin`. The Device Admin receiver remains
  in the manifest for TVs that support Device Owner provisioning.
- Parents can leave kiosk from Menu > 家长设置 (PIN `1234`) by choosing
  "退出播放器，返回电视桌面". The player closes, the TV launcher opens, and the
  accessibility service and boot receiver stay idle until the app is opened
  again from the TV launcher. Opening the app again clears the exit flag and
  restores lock-task mode.
- If the app UI is unavailable, disable the accessibility service and force
  stop the app for maintenance. `lockTaskMode` is part of the installed APK, so
  a build without it is needed to remove the lock completely.

Menu > 家长设置 is protected by a PIN (default `1234`) and contains server
settings, device lock status, the exit-to-TV-home item, update check,
remove-current, crash log, and the PIN change dialog. The normal player menu
only exposes search, queue, cover wall, continue watching, watch report,
playback settings, and queue reload.

## Screenshots

- TV: [subtitle](docs/screenshots/tv-subtitle.png),
  [menu](docs/screenshots/tv-menu.png),
  [continue watching](docs/screenshots/tv-continue-watching.png),
  [watch report](docs/screenshots/tv-watch-report.png)
- Admin: [desktop](docs/screenshots/admin-desktop.png),
  [mobile](docs/screenshots/admin-mobile.png),
  [subtitle editor](docs/screenshots/admin-subtitle.png)
- Remote: [playing](docs/screenshots/remote-control.png),
  [paused](docs/screenshots/remote-paused.png)

Build requirements: JDK on `PATH`, Android SDK Platform 35, and Build Tools
35.0.0. Set `ANDROID_HOME` or pass `-Sdk`.

```powershell
$env:ANDROID_HOME = 'D:\android_sdk'
powershell -ExecutionPolicy Bypass -File .\build.ps1
```

The debug-signed release APK is `build/family-tv.apk` with package
`com.familytv.player`. A separate test build can be installed next to it:

```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1 -TestBuild
adb -s 192.168.2.16:5555 install -r -t build\family-tv-test.apk
adb -s 192.168.2.16:5555 shell am start -n com.familytv.player.test/com.familytv.player.PlayerActivity
```

The test package is `com.familytv.player.test`. Do not uninstall the release
package if its app data should be preserved; the two packages use different
signing keys. The app supports API 23 and higher and has no native libraries.

## Updates

Build a release with a higher `versionCode` and the same signing key, then run:

```powershell
powershell -ExecutionPolicy Bypass -File .\tools\publish-update.ps1 -Deploy
```

The publisher places the APK and a signed manifest under `/updates/family-tv/`
on the configured transfer server. The app checks for updates when it returns to
the foreground and verifies the manifest and APK before opening the installer.
