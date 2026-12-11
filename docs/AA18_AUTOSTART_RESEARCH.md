# AA 18.1 cold-start research: OpenAutoLink comparison

Checked 2026-12-07 against OpenAutoLink v0.1.418 (d5af474) and v0.1.620 (253fb8f). Target: one phone, stock Android 17 / AA 18.1.664444, Tesla browser, no Accessibility, root, ADB, or additional hardware.

## New evidence
- [Issue #66](https://github.com/mossyhub/openautolink/issues/66) confirms cold start was restored using Bluetooth/WPP, not the disabled receiver.
- [v0.1.620 release](https://github.com/mossyhub/openautolink/releases/tag/v0.1.620) removes the phone companion, not the car-side app or physical Bluetooth peer. Phone joins the car's AP.
- [AaWirelessBtServer.kt:306-365](https://github.com/mossyhub/openautolink/blob/253fb8fefd647e64c04ed74245cbb4d4955df067/app/src/main/java/com/openautolink/app/transport/bluetooth/AaWirelessBtServer.kt#L306-L365) publishes SDP/RFCOMM and waits for a remote AA phone connection.
- [DirectWppTransport.kt:105-110,199-238](https://github.com/mossyhub/openautolink/blob/253fb8fefd647e64c04ed74245cbb4d4955df067/app/src/main/java/com/openautolink/app/transport/hotspot/DirectWppTransport.kt#L105-L110) requires a peer on the selected subnet, explicitly excludes the local address, and admits one owned TCP connection. It is not a loopback transport.
- [wireless.proto](https://github.com/mossyhub/openautolink/blob/253fb8fefd647e64c04ed74245cbb4d4955df067/app/src/main/proto/oal/wireless.proto) describes WPP negotiation separate from AAP. This does not establish an accessible same-phone trigger.
- [Open Headunit wireless guide](https://headunit.andrerinas.com/guides/wireless/) still documents the developer server for modern Self-Mode.

Prior experiments did not establish a same-phone WPP/TLS bootstrap; see the acceptance criteria below.

## Implemented in this branch
Reuse PR29 AaBootstrapCapabilities, with explicit package visibility (not an extra user permission). Inspect once per actual Start, log version/role/state/route, and select the existing local 5277 route if the legacy Activity is not accessible. No new transport, no WPP advertisement, no settings changes, no hidden component invocations, no extra permissions. The existing 5277 path can reconnect to a running server; it cannot start a stopped one.

## Next evidence gate
Obtain and inspect the exact Google-signed AA 18.1.664444 base APK (and needed splits); acquisition and on-device tests not completed. Compare caller/permission checks and protocol entry contracts for WifiBluetoothReceiver, WirelessSetupSharedService, DeepLinkResolver and FirstActivityImpl against the 17.9 analysis. Reject routes requiring a second physical peer, private permissions or changes to system flags. Only implement a new bootstrap if an authorized public/available trigger and compatible WPP/TLS handoff are substantiated. Cold-start success requires server initially off, no extra privilege, actual AAP authentication and a rendered browser frame plus input, repeated Stop/Start and reboot on the target phone.
