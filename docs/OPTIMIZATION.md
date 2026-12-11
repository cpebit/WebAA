# WebAA 110 — upstream handoff and acceptance

This contribution consolidates the private engineering candidate at versionCode 110 on the original WebAA source. It is a review candidate, not a public production release. Original authorship is retained. Private development journals and historical artifact links are omitted.

## Implemented changes
- Local Android Auto developer Head Unit Server route, browser-first viewport negotiation and runtime component availability checks; optional legacy startup.
- Session-generation ownership for Start/Stop, transport, media sockets, VPN, hotspot, deferred cleanup and Bluetooth vehicle handoff. Optional consent-based Accessibility automation, with actual state verification and bounded retries.
- Dashboard, permission setup, diagnostics, Quick Settings Stop tile, English/German/Ukrainian resources.
- Selected-car display profiles; Smart Auto, 720p/1080p, portrait geometry, Auto/manual DPI, consistent encoded margins and touch mapping. Geometry is frozen for the active projection; resize observations update the next session.
- One browser source of truth in frontend/src; generated embedded resources, viewport-aware scaling, reconnect handling, WebGL/WebCodecs improvements and audio/input paths.
- Optional trusted browser pairing, QR/code admission, generation-scoped authorization, origin checks and bounded HTTP/WebSocket inputs.
- Reduced transport allocations, TLS copying, H264 buffering overhead and heartbeat work; improved microphone routing and resource cleanup.
- Updated dependency management, R8, unit/UI/JavaScript regression tests, build and APK verification.

## Acceptance and limitations
The original build 110 CI passed compilation, Java/JavaScript regression tests, lint, dependency audit and optimized APK verification. Optional Configuration Cache probe was skipped for that build. This public handoff has not been rebuilt separately. Full vehicle acceptance of build 110 remains outstanding, including repeated cold starts, car handoff, lock/unlock, hotspot and Android Auto shutdown, reverse-camera browser recovery, both display orientations and trusted browser pairing. No controlled battery-life improvement or complete security clearance is claimed.

The stock Android Auto 18.1 same-phone cold-start path without Accessibility or additional privileges is not established. See AA18_AUTOSTART_RESEARCH.md. Hosted frontend changes require separate deployment. Public APK distribution requires maintainer review of identity rights, certificate provisioning, browser TLS security and licensing. No private identity files or APKs are contributed. The original private CI workflow is included as an inactive reference under docs/private-build-workflow.yml; do not activate it for public artifact distribution without reviewing identity provisioning and upload steps.
