# MultiLive

by **YoruC**

An Android app for watching **Bigo Live**, **Tango Live** and **Panda Live** with nothing on screen but the stream:
no chat, no gifts, no pop-ups. It records, takes snapshots, plays in slow motion and keeps everything in its own gallery.

Made for the RedMagic 11S Pro; works on any phone with Android 11 or newer.

## Install

1. Download **[MultiLive.apk](MultiLive.apk)** on your phone and open it.
2. Android asks to allow installing from your browser or file manager: allow it, then tap Install.

## How it works

1. Pick a site on the home screen. It opens inside the app, so you can log in and choose a stream as usual.
2. When a stream starts playing, MultiLive finds the video behind the page and opens it in the **clean player**.
   If it does not open by itself, tap **▶ Open clean player** at the bottom (hold it to choose between several streams).
3. The clean player shows only the video. Chat, gift animations, banners and pop-ups are part of the web page, and the
   page is not shown there at all.

Logging in works like in a normal browser: email, phone, or the **Google / Facebook / Apple** buttons, which open a
sign-in window inside the app (Back closes it). You stay logged in between visits.

## Player

| Button | What it does |
|---|---|
| ⟲ | Back 10 seconds (instant replay) |
| Play / pause | |
| **Slow-mo** | 0.5x; hold for 0.25x; tap again for normal speed |
| **1x** | Speed list: 0.25x to 3x |
| **LIVE** | Jump back to live |
| Camera | Snapshot at the stream's full resolution |
| Red dot | Start / stop recording (MP4 with sound) |
| Speaker | Mute. Recordings still have sound. |
| Corners | Fit / fill the screen |
| Top right | Rotate, small floating window, lock the screen against touches |

Also: tap to show or hide the buttons, double tap for fit / fill, pinch to zoom, drag to move the picture.

Speeds above 1x only do something once you are behind live, for example after slow motion or going back.
When you catch up, the player returns to 1x.

## Recordings and snapshots

They are made from the video frames themselves, not from the screen. So they never contain the top bar, the buttons,
the timer or anything else, they are never black, and zooming or hiding the buttons does not change them.
A recording keeps what you watched: slow motion is recorded as slow motion.

## Gallery

Everything you record or snap is kept inside the app. In the gallery: tap to open, hold to select several, then
**save to the phone gallery** (Movies/MultiLive and Pictures/MultiLive), share or delete.
Settings has a switch to copy everything to the phone gallery automatically.

Uninstalling the app deletes the app's own gallery. What you saved to the phone gallery stays.

## More

- **Favorites**: the star at the top of a page keeps it on the home screen.
- **Open link**: paste any stream page, or a direct `.m3u8` / `.flv` link. Other sites work too if their video can be found.
- **Share to MultiLive**: share a stream link from another app and pick MultiLive.

## Build

```
cd multilive
gradle :app:assembleRelease
```

Needs the Android SDK (platform 35) and JDK 17 or newer.
