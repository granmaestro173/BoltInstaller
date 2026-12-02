# Bolt Installer

A fast, lightweight Android installer for **APK, XAPK, APKS, APKM** and zipped split bundles.

![icon](icon.png)

## Why it's fast

| Step | What Bolt does |
|---|---|
| **Reading a file** | Reads only the ZIP directory with direct positional reads on the file descriptor. Nothing is unpacked. XAPK/APKM metadata (`manifest.json`, `info.json`, `icon.png`) gives name, version and icon right away. Otherwise Bolt builds a tiny manifest+resources-only copy of the base APK, skipping dex, native libraries and assets. The screen shows the exact read time in ms. |
| **Installing** | Splits stream **straight into the Android install session**, several in parallel, with no temp extraction. Uncompressed data uses `FileChannel.transferTo`, which is a kernel-side copy. |
| **Writing less** | Only the splits your phone needs are pre-selected: one CPU type, the closest screen density, and your languages. You can still tick any part manually. |
| **Fewer prompts** | On Android 12+, updates of apps Bolt installed before skip the confirmation dialog. |
| **Finding files** | With optional "All files access", the home screen lists every package in Download, Documents, Telegram and Bluetooth, scanned in milliseconds. |

Also included: OBB game data copied to `Android/obb` automatically, readable failure reasons, a one-tap "Uninstall existing app" when signatures conflict, and long-press to delete a package file. There's no AndroidX and no libraries, so the APK is tiny and starts instantly.

## Build the APK

### Option A – GitHub (no setup on your PC)
1. Create a **private** repository on GitHub and upload everything in this folder (keep the folder structure).
2. Open the **Actions** tab. The *Build APK* workflow runs automatically.
3. When it turns green, open the run and download **BoltInstaller-apk** under *Artifacts*. Unzip it to get the APK.

### Option B – Android Studio
Open this folder in Android Studio, then choose **Build → Generate App Bundles or APKs → Build APK(s)**. To build from the command line instead, run `./gradlew assembleRelease`.
The APK appears in `app/build/outputs/apk/release/`.

## Your signing key – important
The signing key is **not** stored in this repository. GitHub Actions reads it from two repository secrets (Settings → Secrets and variables → Actions):
- `KEYSTORE_BASE64`: the `.jks` file, base64-encoded
- `KEYSTORE_PASSWORD`: its password (key alias `bolt`)

Without them, CI signs with a throwaway debug key. Those builds work, but they can't update each other. Every real release must use the same key.

## First run
1. Tap **Open a package file**, or open any APK/XAPK from your file manager and choose *Bolt Installer*.
2. Android asks once to allow Bolt to install apps. Allow it.
3. Optional: tap **Allow access** on the home screen to list all your package files.

## Notes / limits
- A non-root app cannot skip the very first "Install?" confirmation. That's an Android rule.
- Encrypted APKM files (some newer APKMirror downloads) can't be read.
- Downgrades are refused by Android unless the app is uninstalled first.
- Possible next step: Shizuku mode for fully silent installs.
