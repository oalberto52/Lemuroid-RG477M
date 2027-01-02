# Building Lemuroid Handheld Edition on Windows

## Requirements

- Git for Windows
- Android Studio with bundled Java (JBR)
- Android SDK Platform 37
- Android SDK Build Tools 36.0.0
- Android SDK Platform Tools
- PowerShell

## 1. Clone the repository

```powershell
git clone https://github.com/oalberto52/Lemuroid-RG477M.git
cd Lemuroid-RG477M
git checkout v1.4-RC1
git submodule update --init --recursive
```

## 2. Repair ARM64 symbolic links on Windows

Git may check out symbolic links as small text files on Windows.

```powershell
Get-ChildItem .\lemuroid-cores\bundled-cores\src\main\jniLibs\arm64-v8a -Filter *.so |
Where-Object { $_.Length -lt 200 } |
ForEach-Object {
    $target = (Get-Content -LiteralPath $_.FullName -Raw).Trim()
    $source = Join-Path $_.DirectoryName $target

    if ((Test-Path -LiteralPath $source) -and (Get-Item -LiteralPath $source).Length -gt 200) {
        Copy-Item -LiteralPath $source -Destination $_.FullName -Force
    } else {
        throw "Missing ARM64 core: $($_.Name)"
    }
}
```

Do not commit the locally repaired library files.

## 3. Verify the native cores

The tested release includes 23 ARM64 emulator cores.

See [CORE-INVENTORY.csv](CORE-INVENTORY.csv) for SHA-256 hashes.

```powershell
Import-Csv .\CORE-INVENTORY.csv | ForEach-Object {
    $file = Join-Path ".\lemuroid-cores\bundled-cores\src\main\jniLibs\arm64-v8a" $_.Core

    if ((Get-FileHash $file -Algorithm SHA256).Hash -ne $_.SHA256_APK) {
        throw "Core checksum mismatch: $($_.Core)"
    }
}
```

Do not run the nightly core updater if reproducing this release.

## 4. Configure the Android SDK

Adjust paths for your installation.

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
$env:ANDROID_HOME = "C:\Android\Sdk"

Set-Content .\local.properties "sdk.dir=C:/Android/Sdk" -Encoding ASCII
```

## 5. Build the APK

```powershell
.\gradlew.bat :lemuroid-app:assembleFreeBundleDebug "-Dorg.gradle.jvmargs=-Xmx8192m -Dfile.encoding=UTF-8" --max-workers=2 --no-parallel
```

## 6. APK output

The generated unsigned APK is located at:

`lemuroid-app/build/outputs/apk/freeBundle/debug/lemuroid-app-free-bundle-debug-unsigned.apk`

Align and sign the APK with your own key before installation.
The project maintainer's private signing key is not distributed.

Different signing certificates cannot update the existing
officially signed Handheld Edition installation.

## Notes

- ARM64 release tested on Anbernic RG477M and AYN Odin 2.
- Other architectures have not been validated.
- Game ROMs and BIOS files are not included.
- Google Drive integration is experimental.
- Core hashes identify the tested binaries.
- Core-specific licensing and corresponding source provenance
  remain under review for public binary distribution.

## Credits

Original Lemuroid project by Swordfish90 and contributors.

Handheld Edition modifications by Moran Alberto (oalberto52).

https://github.com/Swordfish90/Lemuroid

The application retains GPL-3.0 licensing.
Third-party components retain their respective licenses.