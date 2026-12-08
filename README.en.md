# MuseRecorder

English | **[中文](README.md)**

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Release](https://img.shields.io/badge/release-v1.10.0-blue)](https://github.com/Shisi141414/MuseRecorder/releases)

> An independent community project, not affiliated with InterAxon Inc. "Muse" is a trademark of InterAxon Inc.
> Author: Han Haoqi (韩浩琦)

A native Android app that connects to the **Muse S (Gen 2 / Athena)** headband — as well as Muse 2016 /
Muse 2 / Muse S Gen 1 — for live EEG, electrode contact quality and battery monitoring, and
**Mind Monitor compatible CSV** recording with event markers. Built for long, stable sessions:
foreground service + wake lock + automatic reconnection.

<p align="left">
  <img src="docs/images/en-1.jpg" width="23%" alt="Overview spectrogram">
  <img src="docs/images/en-2.jpg" width="23%" alt="Overview raw EEG">
  <img src="docs/images/en-3.jpg" width="23%" alt="Overview spectrum">
  <img src="docs/images/en-4.jpg" width="23%" alt="Connect page">
</p>

## Features

| Feature | Description |
|---|---|
| Overview | Connection + signal (RSSI) + battery icon + electrode quality, connect/recording controls, 3-view EEG and 4 quick markers — all in one non-scrolling screen |
| 3 EEG views | Raw (4 channels in independent lanes, shared scale) · Spectrum (1–60 Hz dB) · Spectrogram (waterfall, frequency on X with 5 Hz ticks) |
| Electrode quality | Good/fair/poor per channel + wear detection (local estimation; firmware HSI is not exposed over open GATT) |
| Battery / telemetry | Battery percent (color tiers 60–100 green / 20–59 amber / 0–19 red); voltage & temperature on legacy devices |
| Recording | CSV: EEG (µV, 256 Hz), accelerometer/gyroscope (52 Hz), PPG/optics (64 Hz), battery, HSI columns |
| Event markers | 4 quick keys on overview + 9 renameable keys + custom text; automatic connect/disconnect markers |
| Current event | Pick one from the event list as the current event: it starts timing when a recording starts and ends with it (with an optional note); it stays selected afterwards, so continuing is one tap |
| Stability | Foreground service, wake lock, data watchdog; after a drop the app checks whether the headband is still reachable, reconnects quickly for five minutes, then waits for it to come back; optional battery optimization whitelist, shown clearly when on |
| File management | Recent 15 + full browser (search + today/7d/30d filters), share & delete; "Storage location" opens the folder in the phone's file manager |
| Connection log | Newest-first, 20 entries, color-coded (OK / state / fail / info); saved automatically to `Download/MuseRecorder/connection-log.txt` and kept across restarts |
| Languages | 简体中文 / English, UI and logs switch together |

## Download

Get the latest APK from [Releases](https://github.com/Shisi141414/MuseRecorder/releases)
(`MuseRecorder-v1.10.0.apk`), transfer it to your phone and install (allow unknown sources).
Requires Android 8.0+.

## Drops and reconnection

- After losing its link, the headband waits only about five minutes and then powers itself off to save battery (a community-reported figure, not an official spec).
- For five minutes after a drop the app retries quickly (first checking whether the headband is still reachable), then switches to waiting: the headband reconnects automatically as soon as it is powered on, until you disconnect.
- Switching phone Bluetooth off, or the system stopping the app in the background, no longer loses the reconnect: it resumes when Bluetooth is back on, and the connection is restored if the app is reopened within ten minutes.
- If the link is up but no data arrives for five seconds, the app nudges the headband once; with no data for twelve seconds it treats the link as dropped and reconnects.
- When the data comes back (after a reconnect, or after a nudge) the EEG timestamps restart from that moment, so the CSV keeps a real gap; a reconnect leaves a `BLE_Disconnected` / `BLE_Reconnected` pair of markers.
- Every drop is written to the connection log: who closed the link, how long it had been up, how long the gap was, the last signal and battery level, and whether the headband was still reachable afterwards.
  The log lives in `Download/MuseRecorder/connection-log.txt` — send it to the developer if you run into trouble.
- For steadier long recordings in the background, add the app to the battery optimization whitelist on the Settings page; the page shows clearly when it is on, and you can leave it from there too.

## Current event

- Pick an activity under "Current event" on the overview page (events can be renamed, added and removed). It starts timing automatically when a recording starts, and ends together with the recording — with an optional short note.
- An event stays selected after it ends: next time just tap "Start", or start a recording.
- Switching events while recording ends the previous one and starts the new one right away.
- Each event's name, start/end time, duration and note goes to the event table of that recording (`MuseRecord_…_events.csv`, columns `Event,Start,End,Duration,Note`); the EEG data file itself is untouched.
- "Stop recording" from the notification, or disconnecting by hand (which also stops the recording), ends the event directly without asking for a note.

## CSV format (Mind Monitor compatible)

```
TimeStamp,RAW_TP9,RAW_AF7,RAW_AF8,RAW_TP10,[RAW_AUX,][Accelerometer_X/Y/Z,][Gyro_X/Y/Z,]
[PPG1,PPG2,PPG3,][Optics_0..15,]Battery,HSI_TP9,HSI_AF7,HSI_AF8,HSI_TP10,Elements
```

- `TimeStamp`: `yyyy-MM-dd HH:mm:ss.SSS` (local timezone, RLS dejittered)
- `Elements`: manual markers, `RecordingStart/Stop`, `BLE_Disconnected/Reconnected`
- Differences vs Mind Monitor: no firmware band-power columns; `HSI_*` are local estimates (1=good 2=fair 4=poor)
- Where files live: `Download/MuseRecorder/` on the phone (on Android 9 and earlier: `Android/data/<app package>/files/MuseRecorder/`). The "Storage location" button on the Record page opens this folder; if the phone's file manager cannot, the app falls back to the Downloads folder or shows the full path to copy.

## Building from source

Requires JDK 17 and an Android SDK (platforms;android-35 + build-tools;35.0.0):

```bash
./gradlew assembleRelease
```

Signing: generate your own keystore and create `keystore.properties` (see `app/build.gradle.kts`); the key is never committed.

## Protocol

Automatic dual-protocol detection: Athena (Muse S Gen 2, multiplexed `273e0013/14` stream, 14-bit
LSB-first EEG) and Legacy (Muse 2016/2/S, per-channel characteristics, big-endian 12-bit).
See [docs/PROTOCOL.md](docs/PROTOCOL.md). Bit-exact with
[muse-lsl](https://github.com/alexandrebarachant/muse-lsl) (MIT) and
[BrainFlow PR #779](https://github.com/brainflow-dev/brainflow/pull/779) (MIT).

## License

Code released under [MIT](LICENSE) by Han Haoqi (韩浩琦). Third-party notices: [NOTICE.md](NOTICE.md).
