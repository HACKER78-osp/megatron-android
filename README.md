name: Build MEGATRON Android 14 APK

on:
  push:
    branches: [ main, master ]
  workflow_dispatch:

jobs:
  build-apk:
    runs-on: ubuntu-latest
    steps:
      - name: Checkout Source
        uses: actions/checkout@v4

      - name: Setup JDK 17
        uses: actions/setup-java@v4
        with:
          distribution: 'temurin'
          java-version: '17'

      - name: Setup Android SDK & Gradle 8.7
        uses: gradle/actions/setup-gradle@v4
        with:
          gradle-version: '8.7'

      - name: Compile Debug APK
        run: gradle assembleDebug --no-daemon

      - name: Upload MEGATRON APK
        uses: actions/upload-artifact@v4
        with:
          name: MEGATRON-OnePlus-Android14-APK
          path: app/build/outputs/apk/debug/app-debug.apk
