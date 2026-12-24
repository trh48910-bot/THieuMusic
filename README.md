# HieuMusic

HieuMusic is an Android offline music player with a Rust audio engine and Discord Social SDK 1.11.25943 integration.

## Architecture
- Rust (`rust-core`): MP3 decoding, playback engine, library, playlists and playback snapshot.
- C++/JNI (`android/app/src/main/cpp`): thin native adapter for the Discord C++ Social SDK. The SDK is C++, so this adapter is required; audio/player logic remains Rust.
- Android Java: foreground playback service, MediaSession and lifecycle.
- GitHub Actions: builds Rust for Android ABIs and packages the APK.

## Discord
- Application ID: `1585383852019552390`
- SDK AAR: `android/app/libs/discord_partner_sdk.aar`
- Rich Presence shows "Listening to HieuMusic" with the track title, cover and progress bar. It is cleared while paused.
- Covers are uploaded to a public temporary host (ImgBB when the `IMGBB_KEY` repository secret is set, then x0.at, Uguu, Litterbox) while playing so Discord can show them. x0.at may keep files for days. Switch "Hiện bìa trên Discord" off to keep a picture on the device.
- Presence uses the unauthenticated RPC transport (Social SDK 1.10+ on Android): no OAuth, no `Connect()`. The Discord app must be installed and signed in, with activity sharing enabled.
- The storage dialog shows the last Discord result.
- Per-track cover art is shown in the app, notification and MediaSession. Discord cannot display local image files, hence the upload above.

## Build from a phone
1. Create an empty GitHub repository.
2. From Termux, install Git (`pkg install git`), extract this project and copy the `HieuMusic` folder contents into a local clone of the repository.
3. Commit and push the project. The SDK AAR is about 30 MB; GitHub's browser file uploader may reject it, so use Git from Termux.
4. Open the repository's **Actions** tab.
5. Select **Build HieuMusic APK** and tap **Run workflow** (or push to `main` to trigger it).
6. Open the completed run, scroll to **Artifacts**, and download `HieuMusic-apk`. Extract the artifact to get `HieuMusic-release.apk`.

The release APK is debug-signed for testing. Create and configure your own release keystore before public distribution.
