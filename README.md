# CC2 Control (Android)

A full-screen Android wrapper for the Elegoo Centauri Carbon 2 Community Firmware's
web control center (`http://<printer-ip>:8081`).

## Compatibility

Built against **CC2 Community Firmware 4.4.4** with **Control Center 1.2.29**; also confirmed working on **Control Center 1.2.30**.

The app just shows whatever page the printer serves, so firmware and Control Center updates
normally work without an app update. The parts that depend on how the page behaves today:

- Control Center on port **8081** (changeable in the app settings)
- Camera and snapshot pop-outs opening through `window.open`
- Exports downloading through `blob:`/`data:` links with a `download` attribute

If one of these stops working after a firmware update, start looking there.

## Install

Open the latest release on this repo from the tablet, download `CC2-Control-1.0.N.apk`,
and open it. The first time, Android will ask you to allow installs from your browser.
New builds install over the old one, so the LAN code and settings carry over.

## Features

- Loads the printer's control page full-screen. The LAN code is remembered once you
  verify it, the same as in Chrome.
- Printer address setting (IP or IP:port; port defaults to 8081)
- Keep screen on, optional immersive full screen, and a settings button that can be hidden.
  If you hide it, long-press the app icon and pick **App settings**.
- File uploads from the Files tab, with every file type allowed so `.gcode` shows up
- Live camera and snapshot pop-outs open in a full-screen window with a close button
- Exports and downloads save to `Downloads/CC2`
- Offline screen that retries every 10 seconds
- Links that leave the printer (GitHub, etc.) open in your normal browser
- Remote debugging: with USB debugging on, open `chrome://inspect` on a PC

## Build

GitHub Actions builds on every push to `main` and publishes a release.
To build locally with the Android SDK: `./gradlew assembleRelease`.

The signing key (`app/cc2-signing.keystore`) is committed on purpose, so every build has
the same signature and updates install in place. It's for personal sideloading only.
