# OpenChamber Island

This APK is an external provider for [Essentials](https://github.com/sameerasw/essentials). Keep changes in this repository and treat `vendor/essentials` as an unmodified copy of the official SDK. When updating it, sync both modules, AIDL, R8 consumer rules and license, and update the pinned revision in [README.md](README.md#building) and the links below.

## UI and integration

- **Compact cell, line and Brief:** check [Island providers](https://github.com/sameerasw/essentials/blob/9917a4e07d99f36959a194caee38ca9053889ab1/docs/ISLAND_PROVIDERS.md) before changing payloads or lifecycle. Essentials draws the compact pill and line. Use a single compact cell to leave room for media, stable unique keys, and `priorityOverride` only while decisions are pending. Use `peek` to notify and let the user expand.
- **Expanded view:** read [DESIGN.md](DESIGN.md) and [Expanded view](https://github.com/sameerasw/essentials/blob/9917a4e07d99f36959a194caee38ca9053889ab1/docs/ISLAND_PROVIDERS.md#expanded-view). Share `IslandPanel` across the island, setup and offline demo. Read geometry from `HostInfo`, report natural height via `resize`, and keep `islandSnapshot` above clipping and background. Show full commands and keep the selected decision pinned while events arrive.
- **Gestures, motion and haptics:** check [Island](https://github.com/sameerasw/essentials/blob/9917a4e07d99f36959a194caee38ca9053889ab1/docs/ISLAND.md#gestures). Essentials owns shell transitions and gesture haptics. Keep custom feedback to local in-panel actions and verify it on the remote surface.
- **Settings, controls and localization:** follow the [development guide](https://github.com/sameerasw/essentials/blob/9917a4e07d99f36959a194caee38ca9053889ab1/docs/DEVELOPMENT_GUIDE.md) with Compose and Material 3. Use the theme for settings and the semantic palette in `DESIGN.md` for the island. Keep all UI copy in `res/values/strings.xml` (English default) and `res/values-es/strings.xml` (Spanish). Essentials internal components stay outside the SDK.

## Connection and decisions

- Keep a single SSE stream per hub (covering all its machines) while the host is bound and the screen is on and unlocked. Cancel connections and clear content on screen off, lock or host detach. Recover state on reconnect without periodic polling.
- Requests can be resolved on another client without an SSE event. Preserve pending items on `complete: false`. Before replying, revalidate session, directory, complete request and connection liveness in `Hub.reply`. Block duplicate submissions and automatic POST retries. Route ambiguous requests to OpenChamber. The demo never sends replies.
- Require HTTPS for public hosts. For [local HTTP](README.md#http-on-local-networks), keep the upfront warning and use `Hub`'s client with no proxy and no redirects. Android enables cleartext at app level; `LocalDns` validates IPs on every connection, including SSE reconnects. Store credentials in Android Keystore and keep signing stable so Essentials preserves authorization.

## Verification

- For code changes, run `./gradlew :app:test :app:lintDebug :app:assembleDebug`. For signing, SDK or R8 changes, include the release checks from [README.md](README.md#building).
- When protocol handling changes, cover it in `HubTest` / `ParityTest` / `RelayTunnelTest` with synthetic fixtures. For stale decisions, verify zero POST requests.
- For UI or service changes, verify live with Essentials in an Android emulator. Check affected states on the real island surface. For connection changes, confirm the SSE stream drops `1 → 0` on screen off and returns `0 → 1` on unlock. Only touch physical hardware when explicitly requested.
