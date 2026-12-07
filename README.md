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

## Install on the phone

The APK is signed with the standard Android **debug** key, so the phone
will ask to allow installing from unknown apps for the browser/files app
used to open it. Allow once, then install.
