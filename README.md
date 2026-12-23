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
- Rich Presence sends track title, artist, Listening state and elapsed-time timestamp.
- Discord must be installed, signed in and able to connect. The SDK may require application-side setup/authorization in Discord Developer Portal. Add redirect URI `discord-1585383852019552390:/authorize/callback` if the SDK authorization flow is enabled for this app.
- Local album-art files cannot be sent as Discord image URLs. To show a user-selected cover in Discord, it must be uploaded/hosted at a public HTTPS URL or configured as a Developer Portal asset. The player can still use its local cover in Android UI/MediaSession.

## Build from a phone
1. Create an empty GitHub repository.
2. From Termux, install Git (`pkg install git`), extract this project and copy the `HieuMusic` folder contents into a local clone of the repository.
3. Commit and push the project. The SDK AAR is about 30 MB; GitHub's browser file uploader may reject it, so use Git from Termux.
4. Open the repository's **Actions** tab.
5. Select **Build HieuMusic APK** and tap **Run workflow** (or push to `main` to trigger it).
6. Open the completed run, scroll to **Artifacts**, and download `HieuMusic-apk`. Extract the artifact to get `HieuMusic-release.apk`.

The release APK is debug-signed for testing. Create and configure your own release keystore before public distribution.
