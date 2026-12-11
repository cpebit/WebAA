# WebAA

Open-source release of WebAA (formerly TeslAA).

Web Implementation for Android Auto tuned for Tesla browser.

> **This project is no longer maintained.** The code is published as-is, for reference and for
> anyone who wants to build or continue it. No support is provided, issues and pull requests
> may not be answered, and there will be no further releases from the original authors.

## What's in this repository

| Folder | What it is |
| --- | --- |
| `app/` | The backend: the Android app that runs on the phone. It connects to Android Auto as a head unit, and runs local HTTPS / WebSocket servers that stream the AA screen, audio and touch input. |
| `frontend/` | The frontend: the hosted web page you open in the Tesla browser. It displays the stream and sends touch input back to the phone. See [`frontend/README.md`](frontend/README.md). |

### How it works

1. The WebAA app on the phone connects to Android Auto, acting as a head unit.
2. The car joins the phone's network (hotspot or tethering).
3. In the car's browser you open the frontend (`frontend/`), served from a normal HTTPS domain.
4. The frontend calls the phone's API (`https://<API domain>:8081/getsocketport`) and then opens secure
   WebSockets to it for video, audio and input. The API domain must resolve to the phone and the
   phone must present a valid TLS certificate for it, because the browser refuses insecure connections.

The original deployment used `androidwheels.com` for the page and `api.androidwheels.com` for the
phone, with the phone's TLS certificate downloaded from `cert.androidwheels.com`. That infrastructure
is not part of this release. To run your own you need:

- your own domain and HTTPS hosting for the `frontend/src` files;
- a DNS name for the phone and a valid TLS certificate for it. The app's API hostname, API IP and
  certificate download URL are not editable in the settings screen; change the defaults in
  `app/src/main/java/it/cpeb/teslaa/helpers/SettingConsts.java` and rebuild;
- the API URL in `frontend/src/main.js` (`urlToFetch`) changed to your API domain.

## TLS identities (developer provisioned, not user setup)

The private engineering candidate uses the public AASDK Head Unit identity at pinned revision `9bf6adf933665dee26532201719fac14a047ccf1` (documented by its upstream project as the default identity), plus the existing WebAA browser TLS provisioning endpoint. This is an explicitly selected private compatibility test, not a claim of permission to redistribute a vendor identity. Public distribution requires a separate rights and security review.

Run `bash tools/provision-identities.sh` before building (requires Git, curl, OpenSSL; use Git Bash on Windows). It writes only generated resources under `app/build/generated/webaa-identities/res/raw`. Optional developer inputs `WEBAA_AA_P12` and `WEBAA_BROWSER_P12` may point to provisioned identities in the documented PKCS#12 formats. The build verifies both identities, and the APK includes the files automatically. No previous APK, AASDK native library, or end-user certificate import is needed. The browser identity refreshes using the existing HTTPS endpoint; invalid downloads never replace the last valid copy. If the browser host changes, its certificate and renewal URL must also change.

The public source tree does not contain private keys. Bundled identities are extractable from APKs: this candidate is not suitable for public distribution until a proper credential policy and browser TLS infrastructure are established.

## Building it yourself

### What you need

- **JDK 21** for Android 36 Robolectric tests (application source and bytecode remain Java 17)
- **Android SDK** with platform **API 36** and its build tools. The easiest way is to install
  [Android Studio](https://developer.android.com/studio), which installs both.
- An internet connection for the first build. Gradle 8.11.1 (via the wrapper), the Android Gradle
  Plugin, `protoc` and all libraries are downloaded automatically from Google, Maven Central and JitPack.

No NDK is needed.

### Build with Android Studio

1. *File → Open* and select the project folder.
2. Let the Gradle sync finish.
3. Pick the `germanstoreDebug` build variant and press *Run*, or use *Build → Build APK(s)*.

### Build from the command line

```
# Linux / macOS
./gradlew assembleGermanstoreDebug

# Windows
gradlew.bat assembleGermanstoreDebug
```

If Gradle can't find the SDK, create `local.properties` in the project root containing
`sdk.dir=/path/to/Android/Sdk`.

The APK ends up in `app/build/outputs/apk/germanstore/debug/` and can be installed with
`adb install -r <apk>`. The two identities must already be provisioned by the developer build step.

The isolated debug app is `it.cpeb.webaa.upstreamtest`, minimum Android 8.0 (API 26).

### Release builds

`assembleGermanstoreRelease` produces an **unsigned** APK. To sign it, sign the APK yourself with
`apksigner`, or create your own keystore and re-enable the commented-out `signingConfigs` block in
`app/build.gradle.kts`, which reads `keystore.properties` (gitignored) from the project root:

```
storeFile=/path/to/your.keystore
storePassword=...
keyAlias=...
keyPassword=...
```

Never commit your keystore or `keystore.properties`.


## Community development baseline

Imported from cpebit/WebAA commit 160b0b5a3377baaff02cc4c336106e4f76507171. The original authorship is preserved. This private development branch provisions both identities as generated build inputs, without committing private keys. Do not publish this repository or its historical objects as a public fork. License and credential redistribution must be clarified before public release. This branch includes the PR29 dashboard and session controls adapted to the author’s source. Vehicle compatibility still requires a physical test.

### Recent Android Auto versions

The default connection mode is now the local developer Headunit Server. Turn on the hotspot and tap Start in the dashboard. If the developer Headunit Server is not already running, enable it in Android Auto developer settings or explicitly enable WebAA’s optional Accessibility automation. The local route starts the HTTPS, VPN and WebSocket services first, then waits for the first valid browser viewport before opening 127.0.0.1:5277. The AAP retry window is 30 seconds from that point, not from the time spent waiting for the browser. Stop remains available while waiting; the legacy route is unchanged. Legacy wireless startup is optional. No Accessibility or ADB automation is required for this manual baseline. Browser viewport updates are normalized using DPR when provided. The first local browser observation configures the current AAP session; subsequent resizes preserve negotiated geometry and update the next session. The hosted frontend must also be updated for DPR-aware, non-cropping live layout; an old androidwheels.com page can omit DPR.

### Isolated engineering test APK

The debug variant uses application ID `it.cpeb.webaa.upstreamtest` so it does not replace PR29. Stop PR29 before testing; the two apps cannot own the same ports or VPN simultaneously. The developer-provisioned identities are bundled automatically. Manual import is an advanced fallback only. Use the dashboard to start and stop a session; optional Accessibility automation can enable the AA server and hotspot after consent. For the bundled DPR-aware frontend, use `https://api.androidwheels.com:8081/` only if this API hostname resolves to the phone and has a matching valid TLS identity. This candidate includes the PR29 dashboard, session lifecycle, Bluetooth triggers, per-car display profiles, diagnostics and optional Accessibility controls; it does not replace the existing PR29 app. Test only while parked.

### Video modes

Smart Auto (default for new installations), 720p and 1080p are supported. Existing 480p preferences migrate to 720p. Smart Auto selects the codec from the first browser viewport before local AAP discovery, using the PR29 sizing policy; the legacy route can use its remembered viewport. Geometry and codec remain fixed until the next Start. Protobuf wire enum values are unchanged. The updated browser rejects unsupported modes rather than treating them as 480p.

### Browser source of truth

Edit browser code only in `frontend/src`. Gradle generates the Android raw resources from it at build time, adapting the local API endpoint, Android resource names and inline styles without maintaining a second JS implementation. The hosted frontend must be deployed separately.

Optimization and release gates: [docs/OPTIMIZATION.md](docs/OPTIMIZATION.md).
