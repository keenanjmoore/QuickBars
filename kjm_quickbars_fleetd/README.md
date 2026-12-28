# kjm Quickbars Fleet Sidecar (`kjm_quickbars_fleetd`)

Zero-CGO Go sidecar daemon packaged as a Home Assistant Supervisor add-on for orchestrating **kjm Quickbars** across NVIDIA SHIELD TVs and Google TVs.

## Capabilities
- **HA WebSocket + REST integration**: Subscribes to `state_changed` and `quickbars.fleet.*` events (`ws://supervisor/core/websocket`) and routes shell commands via `androidtv.adb_command` when HA owns the `:5555` ADB socket.
- **Direct Go ADB & mDNS TLS fallback**: Uses `/homeassistant/.storage/androidtv_adbkey` directly for TCP `:5555` and `_adb-tls-connect._tcp.local.` TLS `tcpip:5555` recovery when HA's `androidtv` entity is offline, then reloads the `androidtv` config entry.
- **Sleep-safe & Plex-safe A11y recovery**: Preserves Projectivy/existing accessibility services, skips asleep displays, and defers recovery when `com.plexapp.android` is playing (auto-retrying after playback ends).
- **SHA-256 verified OTA fleet rollouts**: Downloads GitHub release APKs (excluding `shieldlocator`), verifies `.sha256`, streams cleanly over raw TCP port `18190` (`CloseWrite` + EOF drain for `toybox nc`), installs via `pm install -r -f` (internal flash to prevent adopted-storage splits), and invokes `ADB_PROVISION`.

## HTTP API (`:8788`)
- `GET /healthz`
- `GET /api/v1/status`
- `POST /api/v1/locator` (`{"target","mode","mac"}`)
- `POST /api/v1/rebind` (`{"target","force"}`)
- `POST /api/v1/restore-adb` (`{"target"}`)
- `POST /api/v1/rollout` (`{"target","tag","allow_ui_fallback","force","async"}`)
- `GET /apk/latest.apk`
