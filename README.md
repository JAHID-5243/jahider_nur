# Jahider Nur — Android App Project

A minimal native Android WebView wrapper around the Jahider Nur web app.
The whole interface is `app/src/main/assets/index.html` (bundled), so the
app opens instantly with its own launcher icon, full-screen, no browser.

- App name: **Jahider Nur**
- Package: `com.jahid.jahidernur`
- Internet is used only by the map page (OpenStreetMap tiles from
  tile.openstreetmap.de + the Leaflet library) — the wrapper enables
  INTERNET, JavaScript, DOM storage and GPS geolocation prompts.

## Build

Push this project to the GitHub repo and the **Build Jahider Nur APK**
GitHub Actions workflow builds a debug APK automatically (also runnable
manually from the Actions tab). Download it from the workflow run's
artifact `Jahider_Nur_v3_APK` (file `jahider_noor_v3.apk`).

Local build (optional): `gradle assembleDebug` with JDK 17 and the
Android SDK installed.

## Signing — fixed keystore (from v3.2 onward)

The app is signed with its own fixed keystore, `jahider-noor.keystore`
(in the repo root), wired in `app/build.gradle` for both debug and
release builds. Because every build uses the same key, new versions
install **over** the old app on the phone — no uninstall needed.

- Keystore file: `jahider-noor.keystore` (PKCS12)
- Alias: `jahidernoor`
- Store password: `jahidernoor2026`
- Key password: `jahidernoor2026`

⚠️ **Never lose this keystore file or these passwords.** If the
keystore is lost, future updates can no longer be installed over the
old app — the app would have to be uninstalled and reinstalled (losing
its on-phone data). Keep a copy of the keystore somewhere safe.

Note: v3.1 and earlier were signed with the throwaway Android debug
key, so installing v3.2 over v3.1 still needs one uninstall; from
v3.2 onward updates install cleanly over each other.

## Install on the phone

The APK is sideloaded (not from the Play Store), so the phone will ask
to allow installing from unknown apps for the browser/files app used
to open it. Allow once, then install.
