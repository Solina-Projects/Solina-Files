# Solina Files

<p align="center">
  <img src="docs/solina_files_icon_512.png" alt="Solina Files icon" width="120" height="120">
</p>

<p align="center">
  <a href="https://github.com/Solina-Projects/Solina-Files/actions/workflows/build.yml"><img src="https://github.com/Solina-Projects/Solina-Files/actions/workflows/build.yml/badge.svg" alt="Build status"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-AGPL--3.0-2456B3" alt="License: GNU AGPL v3.0 or later"></a>
  <a href="https://github.com/Solina-Projects/Solina-Files/releases"><img src="https://img.shields.io/github/v/release/Solina-Projects/Solina-Files?color=6750A4&label=latest%20release" alt="Latest release"></a>
</p>

Solina Files is an open-source file manager for Android. It covers everyday browsing and file operations, and also the jobs that usually need several separate apps: archives, APK inspection, code editing, remote storage and encrypted private storage.

- Application ID: `ir.solina.files`
- Minimum Android version: 7.0 (API 24)
- License: GNU AGPL v3.0 or later

<p>
  <img src="docs/screenshots/screenshot1.jpg" alt="Single-pane browsing" width="220">
  <img src="docs/screenshots/screenshot2.jpg" alt="Folder actions" width="220">
  <img src="docs/screenshots/screenshot3.jpg" alt="Home with storage overview" width="220">
  <img src="docs/screenshots/screenshot4.jpg" alt="Dual-pane browsing" width="220">
</p>

## Features

**Browsing**
- Single-pane and dual-pane layouts; the dual pane can be split side by side or stacked.
- Tabs, bookmarks, back/forward history and a jump-to-path dialog.
- List and grid views with three density levels.
- Folder size and item count shown next to each folder.
- Search by name (including regular expressions), plus sorting and filtering.
- A home screen with storage usage and shortcuts to images, videos, documents, music and apps.

**File operations**
- Copy, move, rename, batch rename, delete, compress and share.
- Copy or move straight to the other pane in dual-pane mode.
- Deleted files go to the trash first and can be restored.
- Compare two files, and merge or split files.

**Archives and APKs**
- Browse and extract archives, and create new ones.
- Inspect APKs: manifest, DEX, resources, signing certificates. Sign APKs and view split-APK contents.
- Hex editor and nine-patch editor.

**Editing and viewing**
- Built-in code and text editor with syntax highlighting.
- Markdown, PDF, image, audio and video viewers.

**Remote storage**
- Browse SMB, FTP, SFTP/SSH and WebDAV servers like local folders.

**Privacy**
- Encrypted vault using Argon2id and XChaCha20-Poly1305. The key never leaves your device.

**Advanced**
- Termux integration to run scripts and open a terminal in the current folder.
- Root and Shizuku support on devices that allow it.

**Customisation**
- Material 3 Expressive design with light, dark and wallpaper-based colours.
- The bottom bar, selection actions, file sheet and floating buttons can be rearranged in Settings, under the toolbar page.
- Interface languages: Persian (with full right-to-left support), English, Russian and Simplified Chinese.

## Download

Signed APKs are published on the [Releases](https://github.com/Solina-Projects/Solina-Files/releases) page, together with a `SHA256SUMS.txt` file for verification.

| APK | Use it for |
| --- | --- |
| `arm64-v8a` | Most modern 64-bit phones |
| `armeabi-v7a` | Older 32-bit ARM devices |
| `universal` | Any supported device (larger download) |

Debug builds of every pull request are available from the [Actions](https://github.com/Solina-Projects/Solina-Files/actions) page. They are not signed with the release key.

## Build from source

Requirements: JDK 17, the Android SDK and NDK, a Rust toolchain and `cargo-ndk`.

```bash
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk --locked
native/fetch-pdfium.sh
native/build.sh
./gradlew :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/`.

## Releasing

1. Update `solina.versionName` and `solina.versionCode` in `gradle.properties`.
2. Merge to `main` and push a tag named `v<versionName>` (for example `v1.5.0`).
3. The `build.yml` workflow builds the signed APKs and publishes the release. It fails if the tag and `gradle.properties` disagree.

## Contributing

Bug reports and focused pull requests are welcome. Open an [issue](https://github.com/Solina-Projects/Solina-Files/issues) with the app version, Android version, device model, steps to reproduce and logs. Do not attach passwords, private files or access tokens.

## License

Solina Files is licensed under the [GNU Affero General Public License v3.0 or later](LICENSE). Bundled third-party components keep their own licenses.
