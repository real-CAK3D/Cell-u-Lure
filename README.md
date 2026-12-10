# Cell-u-Lure

View and control any of your linked Android phones from any other one, through a floating widget.

- **One Primary phone** hands out the pairing codes and keeps the group's member list. Any number of **Secondary phones** link to it.
- **Once linked, every phone can view and control every other phone**: Primary → Secondary, Secondary → Primary, and Secondary → Secondary.
- Each Secondary links to the Primary with a **one-time 6-character code**. Each code works once and expires after 10 minutes.
- A **floating bubble** stays on screen above other apps. Drag it anywhere, tap it to open the panel, and long-press it to hide it. To bring it back, use the notification or the Quick Settings tile.
- On every phone, the panel lets you **pick which phone to view**, start or stop viewing, turn control on or off, tap and swipe on the live video, press Back/Home/Recents/Notifications/Power, and type text into the other phone.
- The same panel has a **This phone** section: turn this phone's screen sharing on or off, allow or block control, and disconnect whoever is viewing it.
- It runs in the background and starts again after a reboot.

Android 8.0 or newer. Sideloaded APK, not on the Play Store (see "Limits" for why).

## How the phones connect

![Cell-u-Lure architecture](docs/architecture.png)

([Open the diagram](docs/architecture.html) as a page.)

What runs inside the app on each phone, pulled apart layer by layer ([page](docs/exploded.html), [animated](docs/exploded-animated.html)):

![Cell-u-Lure exploded view](docs/exploded.png)

Nobody has to pick a mode. Each time it connects, the app tries the fastest route first:

| Situation | What happens |
|---|---|
| Same Wi-Fi | The phones find each other on the network and connect directly. This works even if the internet is down. |
| Both on Tailscale | WebRTC uses the Tailscale addresses directly. Nothing to set up. |
| Anywhere else (mobile data, other Wi-Fi) | Connection setup goes through Supabase, and the video connects directly over the internet. |
| A carrier blocks direct connections | The video goes through a TURN relay, *if you add one* (Primary → Connection settings). |

- **Video and control never go through Supabase.** Supabase only issues pairing codes and passes the small connection-setup messages. Those messages are end-to-end encrypted with a key unique to each Primary/Secondary pair, so Supabase only sees ciphertext.
- **The video itself** is a WebRTC stream encrypted with DTLS-SRTP, including when it goes through a TURN relay.

**About TURN:** Supabase has no relay service. Most of the time you won't need one. If viewing over mobile data keeps failing with "connection interrupted", sign up for a TURN provider (Metered and Cloudflare both have free tiers) and paste its URL, username and password into **Connection settings** on the Primary. The app sends those settings to the linked phones automatically.

**Data use:** about 250 MB/hour on Low, 700 MB/hour on Medium, and 1.3 GB/hour on High. By default the app switches to Low automatically whenever either phone is on mobile data.

## Install and set up

1. Get the APK: download it from the hub (cak3dcreations.vercel.app) or this repo's latest **Release**, or build it yourself (see "Build" below). Install it on every phone. You'll need to allow installing apps from your browser or file manager.
2. **Primary:** open the app, name the phone, and tap **This is the Primary**. **Each Secondary:** do the same and tap **This is a Secondary**.
3. On **every phone**, grant the permissions the app lists:
   - draw over other apps
   - notifications
   - unrestricted battery
   - **Accessibility** (this is what lets the other phones control this one):
   - In Settings → Accessibility → Installed/Downloaded apps → Cell-u-Lure, turn it on.
   - On Android 13 and later this is blocked for apps installed from a browser. First try to turn it on and tap **Close** on the "App was denied access" message (that unlocks the next step). Then go to App info → **⋮** → **Allow restricted settings**, and turn it on again.
   - On Samsung, if **⋮** has no such option, turn off **Auto Blocker** (Settings → Security and privacy) while you do this.
   - Installing with [Obtainium](https://github.com/ImranR98/Obtainium) or `adb install` avoids the restriction altogether, and Obtainium also installs new releases for you.
4. **Link them:** on the Primary, tap **Get a pairing code**. On the Secondary, enter the code and tap **Link**. The Primary confirms it within a few seconds and sends the member list to every phone, so all the phones then see each other.
5. **View:** on any phone, tap **View** next to a phone under **Phones you can view**, or open the bubble, pick the phone, and tap **▶ View**.

### The "Start now" prompt (Android's rule)

Android always asks permission on the phone itself before an app can capture its screen. The app can't skip this. There are two ways to handle it:

- **Turn sharing on ahead of time.** On the phone to be viewed, tap **Sharing: ON** in its bubble or in the app, then tap **Start now** once. Sharing stays available until you turn it off or the phone restarts, and any linked phone can view it whenever it wants. While nobody is viewing, the capture is paused.
- **Or let the viewer ask.** If sharing is off, the phone being viewed pops up the prompt (and a notification), and someone there has to tap **Start now**.

**Optional, with ADB:** on many phones running Android 13 and earlier, this one-time command makes the prompt go away for good:

```
adb shell appops set com.cellyoulure.app PROJECT_MEDIA allow
```

It does not work reliably on Android 14 and later. Wireless ADB and Shizuku are not needed for anything else.

## Limits

- **You can't hide that sharing is on.** Android shows its own screen-sharing indicator, and the app keeps a notification while it runs.
- **Some apps show black.** Banking apps and DRM-protected video apps block screen capture.
- **No unlocking.** Control can't unlock a phone with a PIN, pattern or password. Turn off the lock or keep the screen on if you need that.
- **Battery settings.** Phones from Samsung, Xiaomi, OnePlus and others may still stop background apps unless the app is set to "Unrestricted" in the phone's own battery settings.
- **Not on the Play Store.** The Play Store doesn't allow apps that use Accessibility for remote control, so the app is installed as an APK.
- **Pairing needs internet.** After pairing, phones on the same Wi-Fi can connect with no internet at all.

## Security model

- **Pairing:** a code is random, works once, expires after 10 minutes, and is stored on the server only as a hash. Too many wrong guesses from one address are blocked for 15 minutes.
- **Keys:** pairing gives each Secondary its own 256-bit key that it shares with the Primary. The Primary also sends every member, over that key, a shared **group key** that Secondaries use to talk to each other. Every setup message is sealed with AES-256-GCM, and anything that doesn't decrypt is ignored.
- **Removing a device:** **Remove** on the Primary deletes that phone's key, **replaces the group key**, and sends the new key only to the remaining phones. The removed phone then needs a new code to link again. A Secondary can also **Leave the group** itself.
- **Control:** a phone only accepts commands from phones in its group, over the encrypted WebRTC connection, and only while **Allow control** is on.

## Build

You need JDK 17 and the Android SDK (platform 35).

```
./gradlew assembleRelease     # app/build/outputs/apk/release/app-release.apk
```

Releases built by GitHub Actions are signed with the project's own key (from the repository secrets), so each new release installs over the previous one. A local build without those secrets is signed with your debug key and won't install over a release.

`gradle.properties` holds the Supabase URL and the anon (public) key for the project that issues pairing codes.

## Supabase pieces

The app uses Supabase for two things:
- **Pairing:** the `cly-pair` edge function (`supabase/functions/cly-pair/index.ts`) issues and redeems codes, using two locked-down tables, `cly_pair_codes` and `cly_pair_attempts` (`supabase/migrations/`). They have no public access; only the function can read or write them.
- **Connection setup:** Realtime broadcast and presence, on a channel per Primary named `cly-<primary device id>`.

## Code map

| File | What it does |
|---|---|
| `LinkService.kt` | Background service: pairing handshake, view requests, sessions, notification |
| `Overlay.kt` | Floating bubble and panel (view other phones, plus this phone's sharing) |
| `MainActivity.kt` | Setup screen: role, permissions, pairing, device list, settings |
| `Signaling.kt` | Encrypted setup messages over Supabase Realtime and the local network |
| `RealtimeClient.kt` / `LanLink.kt` | The two message paths |
| `Session.kt` | One WebRTC connection (video + control channel) |
| `ScreenShare.kt` / `ProjectionCapturer.kt` | Screen capture of the phone being viewed (handles rotation, pause, Android 14 rules) |
| `ControlService.kt` | Accessibility service that performs taps, swipes, keys and typing |
| `PairingApi.kt`, `Crypto.kt`, `Prefs.kt` | Pairing calls, encryption, stored settings |
