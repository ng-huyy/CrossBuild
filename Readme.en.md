# CrossBuild Structure

[English](Readme.en.md) | [Tiếng Việt](Readme.md)

Version 1.1.5

## Installing CrossBuild in a project

From the project root, run the following commands. Gradle 8.x must be installed and available on `PATH`; verify with `gradle --version`.

```sh
git submodule add https://github.com/ng-huyy/CrossBuild.git build-tools
```

## Directories

```text
root:
  -> build-tools: Build tools
  -> windows -> build.gradle.kts: Build tools for the Windows C++ application -> task: windows
  -> flutter -> windows: Flutter Windows build configuration
                        -> manifest.json
                        -> The first .iss file in this directory is used to build the installer in the project root's /dist directory for deployment.

  -> uwp     -> build.gradle.kts: UWP build
  -> uwp-res -> UWP resources
  -> uwp-store: Store distribution build

  -> android
             -> app: Main module containing source code with long-term support (LTS)
             -> global: Official Google Play release
             -> wear: Wear OS module

  -> deploy  -> exe.txt: Token for deploying the Windows EXE installer
             -> uwp.txt: Token for deploying the UWP app bundle (APPXBUNDLE)
             -> uwpzip.txt: Token for deploying the UWP ZIP package
```

The Google Play Store deployment key is located one directory above the project root:

```text
../vnapps-publish.json
```

## Tasks

```powershell
gradle -p build-tools windows          # Build and deploy the Windows C++ package
gradle -p build-tools flutter-windows  # Build and deploy the Flutter Windows package
gradle -p build-tools flutter-linux    # Build and deploy the Flutter Linux ZIP package
gradle -p build-tools uwp              # Build and deploy the UWP package
gradle -p build-tools apk              # Build and deploy the APK package
```

## Versioning rules for VC14 projects

Every C++ project built with Visual Studio 2015 / VC14 must have two files, `BuildInfo.rc.h` and `BuildInfo.h`, in the project directory alongside `manifest.json` and the `.vcxproj` file.

`manifest.json` is the single source of version information. The two headers are generated from the manifest; do not maintain separate versions in C++ code, resources, or Inno Setup configuration.

### BuildInfo.rc.h

Contains macros for the Windows resource compiler:

```cpp
// Generated from manifest.json by Gradle vc-innit.
#define APP_FILE_VERSION 1,1,15,0
#define APP_VERSION_TEXT "1.1.15\0"
```

- `APP_FILE_VERSION`: Four comma-separated numeric components. If `version` has only three components, append `0`.
- `APP_VERSION_TEXT`: The `version` string from the manifest, followed by the terminating `\0` character.
- Each version component must be in the range `0..65535`, as required by the EXE version resource.
- The `.rc` file must include `BuildInfo.rc.h`, use `APP_FILE_VERSION` for `FILEVERSION`/`PRODUCTVERSION`, and use `APP_VERSION_TEXT` for the `FileVersion`/`ProductVersion` strings.

Example:

```rc
#include "BuildInfo.rc.h"
1 VERSIONINFO
FILEVERSION APP_FILE_VERSION
PRODUCTVERSION APP_FILE_VERSION
BEGIN
    BLOCK "StringFileInfo"
    BEGIN
        BLOCK "040904b0"
        BEGIN
            VALUE "FileVersion", APP_VERSION_TEXT
            VALUE "ProductVersion", APP_VERSION_TEXT
        END
    END
    BLOCK "VarFileInfo"
    BEGIN
        VALUE "Translation", 0x409, 1200
    END
END
```

### BuildInfo.h

Contains the application identity and version for use by C++ code:

```cpp
#pragma once
// Generated from manifest.json by Gradle vc-innit.
namespace BuildInfo {
static const wchar_t* const ApplicationId = L"windows.remotekeys";
static const wchar_t* const Version = L"1.1.15";
static const unsigned long Build = 15;
}
```

Required mapping:

| Manifest field | Generated value |
| --- | --- |
| `applicationId` | `BuildInfo::ApplicationId` |
| `version` | `BuildInfo::Version`, `APP_FILE_VERSION`, `APP_VERSION_TEXT` |
| `build` | `BuildInfo::Build` |

`build` must be a non-negative integer within the range of VC14's `unsigned long`. Read it directly from the manifest; do not derive the build number from the third component of `version`.
