![banner](https://github.com/georgslabcom/minimap_android/blob/main/images/banner.png?raw=true)

# minimap for Android

An offline navigation application for Android, built on the minimap C driver. The driver
performs all map operations: rendering, address and place search, route calculation,
matching of GPS positions to the road network, and turn-by-turn guidance. The Kotlin layer
provides the user interface, location, speech output and file handling.

This repository contains the sources of the application. The driver is included as a Git
submodule that refers to the [minimap](https://github.com/georgslabcom/minimap) repository.

| | |
|---|---|
| Application version | 0.46a |
| Required driver version | 2026-12-05.9 (the revision the submodule refers to) |
| Supported Android versions | 8.0 (API level 26) and later |
| Supported architectures | `arm64-v8a`, `armeabi-v7a`, `x86_64` |
| Third-party libraries in the application | none |

## Contents

- [Features](#features)
- [Obtaining the sources](#obtaining-the-sources)
- [Repository layout](#repository-layout)
- [Requirements](#requirements)
- [Building](#building)
- [Installation](#installation)
- [Map data](#map-data)
- [Troubleshooting](#troubleshooting)
- [Scope of this repository](#scope-of-this-repository)
- [License](#license)

## Features

- Offline vector maps with a day and a night appearance, in portrait and landscape
  orientation.
- Address and place search, and a list of favorite destinations.
- Route calculation and turn-by-turn navigation with spoken announcements through the
  text-to-speech engine installed on the device.
- Automatic recalculation when the route is left.
- Optional traffic information (closures and delays along the route) from the TomTom
  Traffic API. This requires an API key, which the user enters in the application; no key
  is included.

## Obtaining the sources

Clone the repository together with its submodule:

```sh
git clone --recurse-submodules https://github.com/georgslabcom/minimap_android.git
```

If the repository was cloned without `--recurse-submodules`, the directory `minimap/` is
empty. Fetch the submodule afterwards:

```sh
git submodule update --init
```

## Repository layout

| Path | Contents |
|---|---|
| `minimap_android/` | The application: Kotlin sources, the native application core (C), resources, and the Gradle build. |
| `minimap/` | Git submodule: the [minimap](https://github.com/georgslabcom/minimap) repository, at the revision this version of the application is built against. |
| `minimap/c/` | The minimap C driver. It is compiled as part of the application build. |
| `minimap/python/` | The map encoder; see [Map data](#map-data). |

The build expects the application and the driver at these locations. The location of the
driver can be overridden; see [Troubleshooting](#troubleshooting).

## Requirements

**Build host:** Linux, macOS or Windows, with approximately 3 GB of free memory, 4 GB of
free disk space, and an internet connection. The first build downloads Gradle and the
build plugins.

**Software:**

| Component | Version | Source |
|---|---|---|
| Java Development Kit | 17 | Distribution package (for example `openjdk-17-jdk`) or <https://adoptium.net> |
| Android SDK command-line tools | current | <https://developer.android.com/studio#command-line-tools-only> |
| Android SDK Platform | 35 | installed with `sdkmanager`, see below |
| Android SDK Build-Tools | 35.0.0 | installed with `sdkmanager` |
| Android NDK | 27.2.12479018 | installed with `sdkmanager` |
| CMake (Android SDK package) | 3.22.1 | installed with `sdkmanager` |

Android Studio is not required. An existing Android Studio installation provides the JDK
and the SDK; in that case, install any missing SDK components through its SDK Manager and
continue with step 2 of [Building](#building).

## Building

### 1. Install the Android SDK components

Extract the command-line tools so that `sdkmanager` is located at
`<sdk>/cmdline-tools/latest/bin/`, where `<sdk>` is the chosen SDK directory (for example
`~/Android/Sdk`). Accept the licenses and install the required components:

```sh
export JAVA_HOME=/path/to/jdk-17
cd <sdk>/cmdline-tools/latest/bin
./sdkmanager --licenses
./sdkmanager "platform-tools" "platforms;android-35" "build-tools;35.0.0" \
             "ndk;27.2.12479018" "cmake;3.22.1"
```

### 2. Configure the SDK location

Create the file `minimap_android/local.properties` containing the absolute path of the SDK
directory:

```properties
sdk.dir=/home/user/Android/Sdk
```

This file is specific to the build host and must not be committed.

### 3. Build the release package

```sh
export JAVA_HOME=/path/to/jdk-17
cd minimap_android
./gradlew assembleRelease
```

On Windows, use `gradlew.bat assembleRelease`.

The first build takes several minutes. The resulting package is written to:

```
minimap_android/app/build/outputs/apk/release/app-release.apk
```

### Signing

The release package is signed with the Android debug key, which the build generates on the
build host. The package can therefore be installed directly, but it is not suitable for
distribution through an application store. A package built on one host cannot be installed
over a package built on another host; the existing installation must be removed first.

## Installation

With the device connected and USB debugging enabled:

```sh
<sdk>/platform-tools/adb install -r minimap_android/app/build/outputs/apk/release/app-release.apk
```

Alternatively, copy the package to the device and open it there. Android requests
permission to install applications from that source.

## Map data

The application is delivered without map data. It reads map files in the `.mmap` format,
which are produced from OpenStreetMap extracts by the encoder of the minimap project. The
encoder is located in `minimap/python/`; its use is described in the
[minimap documentation](https://github.com/georgslabcom/minimap#readme).

To add maps, copy the `.mmap` files to the device and import them in the application under
**Menu → Settings → Maps → Import…**.

Map data derived from OpenStreetMap is © OpenStreetMap contributors and is available under
the [Open Database License](https://www.openstreetmap.org/copyright).

## Troubleshooting

| Message or symptom | Cause and resolution |
|---|---|
| `minimap C driver not found` | The submodule has not been fetched, so `minimap/` is empty. Run `git submodule update --init` in the repository. To use a driver at another location: `./gradlew assembleRelease -PminimapCDir=/path/to/minimap/c` |
| `The minimap driver in ... is version ..., the app was adapted to ...` | The submodule refers to another driver revision than this version of the application needs (see the table at the top). Run `git submodule update` in the repository to check out the recorded revision. |
| `SDK location not found` | `local.properties` is missing or contains an incorrect path. See step 2 of [Building](#building). |
| `NDK not configured` or `CMake '3.22.1' was not found` | A required SDK component is not installed. Repeat the `sdkmanager` command in step 1. |
| `Unsupported class file major version`, or Gradle fails to start | `JAVA_HOME` does not refer to a JDK 17 installation. |
| The Gradle daemon terminates, or an out-of-memory error is reported | Insufficient free memory. Close other applications. The build is configured for a Gradle heap of 1.5 GB (`gradle.properties`). |

## Scope of this repository

This repository contains the sources required to build the application package. The test
suites and the developer documentation of the application are not included: they depend on
map files and tools of the two source projects and are not required for a build.

## License

This project is released under the MIT License; see [LICENSE](LICENSE). The minimap driver
is subject to the license in its own repository.
