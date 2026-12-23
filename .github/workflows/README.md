# MEGATRON — Native Android 14 Cloud Build Guide (₹0 Budget)

You do NOT need Android Studio or a high-RAM PC. Build your APK in the cloud for free using GitHub:

1. Create a free GitHub account at https://github.com
2. Create a new repository named `megatron-android` (Private or Public).
3. Extract this downloaded ZIP and upload all files (including `.github/workflows/build-apk.yml`) to the repository.
4. Click the **Actions** tab on GitHub -> Select **Build MEGATRON Android 14 APK** -> Click **Run workflow**.
5. After ~3 minutes, download the `MEGATRON-OnePlus-Android14-APK` artifact zip and extract `app-debug.apk`.
6. Transfer `app-debug.apk` to your OnePlus (Android 14), tap to install, allow "Install from unknown sources" for your File Manager, and grant Microphone/Camera/Notification permissions.
