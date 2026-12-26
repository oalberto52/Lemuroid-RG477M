# Building Lemuroid RG477M on Windows

## Requirements

- Git for Windows
- Android Studio
- Android SDK Platform 37.0
- Android SDK Build Tools 36.0.0
- Android SDK Platform Tools
- Java (Android Studio bundled JBR)
- PowerShell

## 1. Clone the repository

```powershell
git clone https://github.com/oalberto52/Lemuroid-RG477M.git
cd Lemuroid-RG477M
git checkout v1.0-community
git submodule update --init --recursive
```

## 2. Fix native library symbolic links

On Windows, Git may check out symbolic links as small
text files instead of actual native libraries.

The following workaround was used for the Community build:

```powershell
Get-ChildItem .\lemuroid-cores\bundled-cores\src\main\jniLibs -Recurse -Filter *.so |
Where-Object { $_.Length -lt 200 } |
ForEach-Object {
    $target = (Get-Content -LiteralPath $_.FullName -Raw).Trim()
    $source = Join-Path $_.DirectoryName $target

    if ((Test-Path -LiteralPath $source) -and (Get-Item -LiteralPath $source).Length -gt 200) {
        Copy-Item -LiteralPath $source -Destination $_.FullName -Force
        Write-Host "Fixed: $($_.Name)"
    } else {
        Write-Warning "Unavailable: $($_.FullName)"
    }
}
```

All 23 ARM64 cores were restored successfully.

Some cores are unavailable for other architectures.
This release targets the ARM64 Anbernic RG477M.

Do not commit the locally repaired library files.

Reference:
https://gitforwindows.org/symbolic-links

## 3. Configure the Android SDK

Adjust these paths to match your installation.

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
$env:ANDROID_HOME = "C:\Android\Sdk"

Set-Content -Path .\local.properties -Value "sdk.dir=C:/Android/Sdk" -Encoding ASCII
```

Make sure the required SDK packages are installed
and their licenses have been accepted.

## 4. Build the APK

```powershell
.\gradlew.bat :lemuroid-app:assembleFreeBundleDebug "-Dorg.gradle.jvmargs=-Xmx8192m -Dfile.encoding=UTF-8" --max-workers=2 --no-parallel
```

## 5. APK output

The generated APK is located at:

`lemuroid-app/build/outputs/apk/freeBundle/debug/lemuroid-app-free-bundle-debug.apk`

## 6. Published APK checksum

SHA256:

`A0D4ECA984B95E15DE526231D2076F9B85D47CE869FA5D96511A49473CEF3B96`

Locally generated APKs may have different checksums
due to signing keys and build environment differences.

## Notes

- No BIOS files or game ROMs are distributed.
- This is an experimental community modification.
- The build procedure targets Windows and ARM64.
- Other architectures have not been validated.

## Credits

Original Lemuroid project by Swordfish90 and contributors.

RG477M modifications by oalberto52.

Original source:
https://github.com/Swordfish90/Lemuroid

Licensed under GPL-3.0.
