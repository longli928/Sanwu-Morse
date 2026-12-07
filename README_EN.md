# Sanwu Morse — Real-time Morse Code Sender for SANWUTorch

Chinese version: [README.md](README.md)

An independent minimal Android test app.

- Language: Kotlin, AndroidX, minSdk 26 / targetSdk 34

## Read Before Use

### 1. Unlock with the official app first

Connect the official app first, unlock the torch, then connect it in this app.

### 2. Power is capped by the official app

The power percentage in this app is limited by the power percentage set in the official app. For example, if the torch is 1W max but the official app is set to 50%, this app's 100% only gives 0.5W. Set the mode to constant-on in the official app, or set the brightness in the official app first, then send Morse code from this app.

### 3. Power slider disabled at 100% laser power

For safety, when the laser power is 100% in the official app, the power slider in this app does not work.

## Features

- BLE scan: same strategy as the original app, 6-second scan, sorted by RSSI strongest first, auto-connects to the first match.
- Connect, subscribe to notifications, auto turn-off on disconnect. Authentication is not done in this app (authenticate in the official app first).
- Real-time Morse playback: enter a 0/1 code, sent bit by bit in real time with the saved parameters; parameters (interval, start/end power, light source, send mode) persist on the phone; saved presets with custom names (tap to send, long-press to delete).
- Power slider: manual verification on the home page, 0–100% in 0.1% steps; 0% sends literal power 0.
- Logs are saved to files and can be exported: `Android/data/com.longli.sanwumorse/files/logs/`, latest 5 kept.
