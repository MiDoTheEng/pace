# Pace

A better companion app for the **CMF Watch Pro 2** on Android (built for a Nothing Phone 3a).

- Stays connected in the background (foreground service + auto-reconnect), so notifications actually arrive
- Notifications from the apps you pick, newest message only, no duplicates, queued while the watch is out of range
- Incoming calls, music info + controls, find my phone / find my watch
- Syncs steps, heart rate, SpO2, stress and **workouts with GPS + heart rate**
- Gets workouts onto **Strava** for free (one tap via Strava's upload page), or fully automatic with a Strava subscription

## Install
Download `Pace.apk` from the **latest** release and install it.

## First run
1. In Nothing X: *My devices → Device settings → Unbind device*, then disable/uninstall Nothing X (two apps can't hold the watch at once).
2. Open Pace, allow Bluetooth + notifications, tap **Find watch**, pick your watch.
3. Finish the checklist: notification access + unrestricted battery.
4. Settings → Strava → **Log in to Strava** (free). After each sync you get a notification; tap it and Pace opens
   Strava's upload page with the workout files already picked — just tap *Save & View*.
   With a Strava subscription you can instead use the API for fully automatic uploads (Settings → Strava).

## License
GNU AGPL v3 or later. The CMF watch protocol (pairing, encryption, data formats) is ported from
[Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge) (CMF Watch Pro support by José Rebelo), which is AGPL-3.0-or-later.

## Notes
- **Strava login:** Google sign-in is blocked by Google inside apps. Use your Gmail address with "Email me a code" instead.
- **Watch faces:** main page → Watch faces → Get faces opens the Face Store: ~950 community faces from [fmc.tools](https://fmc.tools) (mirrored by [fmc-backup](https://github.com/raunak51299/fmc-backup)). Faces you install stay in your gallery so you can switch with one tap. Upload flow follows [cmf-watch-utils](https://github.com/cmf-tech-community/cmf-watch-utils) (AGPL-3.0, verified on hardware).
- The app follows your phone's colours (Material You) and light/dark mode.
