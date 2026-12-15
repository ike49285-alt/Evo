# Evo for Android

A real Android app around the same game the web build runs: `index.html`,
`style.css` and `dist/` are bundled into the APK and shown in a WebView, with
no internet needed.

## Install

On the phone, open

    https://github.com/ike49285-alt/Evo/releases/latest/download/evo.apk

and install it. The first time, Android asks you to allow installs from your
browser (or Files app); allow it for that app. Later builds install over the
old one and keep your run.

## Updates

The app checks GitHub for a newer build when it opens, and again when you come
back to it if it's been 6 hours. If there is one, a banner offers it: **Update**
saves your run, downloads the new build and opens Android's installer, where
you confirm. The first time, Android asks you to allow installs from Evo.
**Save Data → Check for updates** checks right away.

It never installs anything by itself, and only offers builds from this repo's
releases. Android also refuses any update not signed with the same key as the
installed app. Only pushes to `claude/android-app` and the main branch publish
releases, so experimental branches never reach the phone.

## What's different from the web build

- **Saves go to a file** in the app's own storage (`evo-save.json`), written
  atomically every 5 seconds and whenever the app goes to the background. No
  5 MB browser cap, and nothing clears it except uninstalling the app.
- **Android backup** includes the save file, so if backup is on for your
  Google account, a run can follow you to a new phone or a reinstall.
- **Save Data → Download .json** opens Android's "save as" picker (Downloads,
  Drive, anywhere). **Open a saved file…** loads a run from a file, which is
  how you bring over a run exported from the web version.
- **It asks for internet only to check for updates.** The game itself runs
  offline.
- **In the background, the simulation pauses** instead of running down the
  battery. Back sends the app to the background rather than closing it.

The page side of all this is `src/native.ts`; the Android side is
`app/src/main/java/app/evo/terrarium/MainActivity.java`. In a browser the
bridge is absent and everything behaves exactly as before.

## Building

GitHub Actions builds it on every push that touches the game or this folder
(`.github/workflows/android.yml`) and publishes a release. To build locally
you need JDK 17, Gradle 8.14 and the Android SDK (Android Studio has all
three):

    npm run build                     # tsc, if you changed src/
    cd android && gradle assembleRelease
    # -> app/build/outputs/apk/release/app-release.apk

## About the signing key

Android only installs an update over an app if both are signed with the same
key, so the key must never change, or you would have to uninstall (and lose
the run) to update. `app/evo-signing.p12` is that key, committed on purpose
so every build is signed the same way.

The trade-off: the key is public, so it proves nothing about who built an
APK. Only install Evo from this repo's releases. If this ever goes on the
Play Store, it needs a private key kept in a GitHub secret instead.
