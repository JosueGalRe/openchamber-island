# OpenChamber Island

External Dynamic Island provider for [Essentials](https://github.com/sameerasw/essentials) to monitor and answer [OpenChamber](https://github.com/JosueGalRe/openchamber) sessions on Android 11 and later. Uses a single compact cell so Essentials can share space cleanly with the camera cutout, media playback and other indicators.

<img src="docs/images/compact.png" width="350" alt="Active sessions, pending decision and result in the compact island">
<img src="docs/images/permission.png" width="350" alt="Permission card with machine, project, model, context and full command before approving or rejecting">

> **Compatibility:** Built and tested against **Essentials 23.1+** and [OpenChamber](https://github.com/JosueGalRe/openchamber) (companion to [openchamber-droplet](https://github.com/JosueGalRe/openchamber-droplet)). Optional hub features such as remote machine status, workflows, lead updates and Private Relay gracefully degrade if a server does not advertise them.

## Setup

1. Install **Essentials** and the **OpenChamber Island** APK from Releases (updates work in place with [Obtainium](https://github.com/ImranR98/Obtainium) as long as the signing key stays stable). The built-in preview works offline with simulated actions.
2. Enter your hub address with scheme and port, for example `http://192.168.1.20:4097` on a home LAN or `https://hub.example.com` over the Internet. Use the host machine's IP—`localhost` points to the phone. Enter your OpenChamber password or a client token (`oc_client_…`). Passwords are exchanged for a token at `/auth/session`, and credentials are stored encrypted in Android Keystore.
3. Tap **Open Essentials**. Enable **Island**, then authorize **OpenChamber Island** under **Island → Island apps**. Essentials verifies the APK signature on every connection. You can reorder providers under **Re-order**.
4. Tap the island to expand. A raised hand indicates pending decisions. You can approve once or reject short single-line `bash` commands and answer questions directly from the island. To use **Open in OpenChamber**, install the OpenChamber mobile app and connect it to the same hub.

### Languages

English is the default language, with **Spanish (Español)** included as an optional language. Because the Essentials provider SDK does not forward host locale, OpenChamber Island follows Android's per-app language settings (Android 13+) and provides an in-app **Language** selector (**English**, **Español**, or **System**) that updates setup, compact pills, Brief cards and expanded views immediately.

### Private mode

Before screen sharing, turn on **Private mode** in OpenChamber Island. Both the island and Brief display only status and counts, hiding session titles, commands, host addresses and actions. Turning it back off restores details immediately. The setting persists across hub disconnects.

## Answering questions

- For simple text questions with two to five options, **tapping an option submits immediately**. When custom answers are allowed, tap **Other answer**, type right in the island and tap **Send**.
- For multi-field forms, use **Next** and **Previous** to review your draft across text, numeric, boolean, single-choice and multi-select fields with inline validation and limits. **Send** enables on the last question once valid.
- Supports workflow questions (with or without a session), lead digest questions, live and deferred rendered pages, and interactive OpenUI cards in the latest assistant message.
- Interprets simple `Choice`, `Input` and `Button` OpenUI trees. For HTML pages or unsupported controls, you can open the full page in OpenChamber or submit a standalone note (**sending a note answers the page**). No HTML or scripts are executed on the phone. Secrets, conditional forms and unrecognized requests are routed to OpenChamber.

## Brief, Focus and Quotas

In **Brief**, tap the OpenChamber card to open the shared session panel. Tap the pin icon on any active or recent session to pin it to the top—even after it finishes or across screen locks. Swipe right to return to Brief.

At the top of Brief you get two actions:

- **Focus:** filter activity, results, warnings and unlock recaps to a single session or project, or toggle **Silence 30 min** to pause non-urgent alerts without hiding permissions or questions.
- **Quotas:** view remaining usage windows and local reset times grouped by machine (the hub and online remote machines).

## Sessions, tabs, pagination and results

In **View sessions**, active sessions and history split into segmented **Active** and **Recent** tabs whenever both are present (with an orange dot on **Active** if decisions arrive while browsing **Recent**). Long lists paginate into full-width pages with **Previous** / **Next** controls at the bottom so rows are never sliced mid-line; vertical side arrows remain as an automatic fallback for non-paginated views or very large font scales. Panel height adapts dynamically to screen size and camera clearance (up to `520 dp` for lists/details and `480 dp` for forms and text input).

<img src="docs/images/sessions.png" width="350" alt="Expanded island with Active and Recent tabs, compact rows and bottom pagination">
<img src="docs/images/agents.png" width="350" alt="Expanded agent group with aligned elapsed time and context percentage">

- **Compact rows:** single-line ellipsized titles with elapsed time on the right; project, machine, model name and remote machine status on the second line with context percentage pinned to the right in monospace beneath the elapsed time; a third line appears only for pending requests, warnings, retries or an active tool.
- **Priority & machine health:** sessions with pending decisions, failures or warnings sort above healthy turns. Remote machines show free slots or unreachable/refused/needs-update status, blocking mutating actions while the hub cannot reach the machine.
- **Subagents & child sessions:** tap the agent counter under a parent session to inspect active and finished subagents. Owned child sessions (`operator-child`, `workflow-agent`, subagents) report under their parent without cluttering banners, **Recent** or unlock recaps.
- **Safety net & workflows:** permissions held by OpenChamber's safety net explain the hold category in yellow and route to OpenChamber with no quick approval. Workflows awaiting approval appear as decisions (**Approve** / **Decline**), show live phase and agent progress while running, and emit short completion/failure notices.
- **Warnings, Queue & Stop:** a yellow warning triangle marks 5 min of inactivity, a shell command running over 10 min, or the same tool failing 3+ times in a row. While a turn is running, tap **Queue** next to **Stop** to queue a follow-up instruction (`delivery: "queue"`), or tap the red square to confirm interrupting the turn while keeping existing file changes.
- **Lead updates, news & unlock recap:** user-triggered lead replies appear in blue (**Lead update**) while autonomous lead wakes stay silent unless they fail or ask a question. Short news banners cover account/model failovers, workflow outcomes, scheduled task failures and linked pull requests (configurable per category in setup alongside **Silence 30 min**). On unlock, a single dismissible recap groups completed sessions and still-pending requests.
- **Quick replies & diffs:** open any item in **Recent** (up to 10 sessions in memory) to inspect its preview, expand per-file `+ / −` diffs, and tap **Quick reply** with contextual preset chips (for file changes, failing tests, errors or follow-ups; omitted on non-failed lead updates).

## HTTP on local networks

**Connect over HTTP** is limited to private IPv4 ranges, loopback, local IPv6 (`fc00::/7`), Tailscale CGNAT (`100.64.0.0/10`), single-label hostnames, and `.local`, `.lan`, `.home.arpa` or `.ts.net` suffixes that resolve to an allowed local IP. Every HTTP connection—including SSE reconnects—validates resolved IPs via `LocalDns` and bypasses system proxies and redirects.

**HTTP transmits credentials and payloads unencrypted and does not authenticate the hub.** Prefer HTTPS or a trusted VPN, and disconnect a LAN IP before joining an untrusted network.

## LAN, Tailscale and Private Relay

1. While connected on LAN with private mode off, tap **Add Tailscale** to record the hub's `serverId` and configure a Tailscale IP or `.ts.net` fallback (HTTPS on LAN requires HTTPS on Tailscale).
2. If your hub enables **Private Relay** under **OpenChamber → Remote Access**, OpenChamber Island detects it automatically on sign-in (or via **Enable Private Relay**) and stores the relay URL, `serverId` and host P-256 public key encrypted in Android Keystore. Relay traffic uses end-to-end encryption (ECDH P-256, HKDF-SHA-256, AES-256-GCM) with strict frame counters multiplexing HTTP, SSE and WebSocket streams.

On connect, network change or reconnect, the app probes `/health` without credentials, prefers LAN, falls back to Tailscale, then Private Relay, and sends the token only over the selected route.

## Architecture and lifecycle notes

- Maintains a single SSE stream (`/api/notifications/stream`) per hub while Essentials is bound and the phone is unlocked. Screen off, lock or host detach cancels the stream and clears in-memory history—no periodic polling and no foreground service.
- Opens the live tool WebSocket only while the expanded session list is showing running turns.
- Revalidates session, directory, request state and connection liveness before every mutating POST (`reply`, `interrupt`, `prompt`, `queue`), with duplicate suppression and zero automatic POST retries.

## Building

Requires Android SDK 37, `ANDROID_HOME` and JDK 25:

```sh
./gradlew :app:test :app:lintDebug :app:lintRelease :app:assembleDebug :app:assembleRelease
```

APKs are written to `app/build/outputs/apk/`. Release builds sign automatically when `~/.android/openchamber-island/release.p12` (alias `island`) and `storepass` exist; keep both private and backed up so upgrades preserve Essentials authorization. Without them, an unsigned release APK is produced.

`vendor/essentials` bundles `island-sdk`, `island-sdk-compose` and R8 rules from [Essentials `9917a4e`](https://github.com/sameerasw/essentials/tree/9917a4e07d99f36959a194caee38ca9053889ab1). Its [MIT license](app/src/main/assets/essentials-LICENSE.txt) is included in the repository and packaged inside the APK.

## Verification

Verified on an Android 17 arm64 emulator (`1344×2992 @ 480 dpi`) with Essentials 23.1 and synthetic hub fixtures: in-place signed upgrades preserving Keystore credentials and Essentials authorization, live SSE `1 → 0 → 1` screen-off/unlock lifecycle, permissions, multi-field forms, OpenUI cards, workflows, safety-net holds, per-machine quotas, queued prompts, contextual quick replies, English/Spanish live language switching, and the compact tabbed/paginated island layout, backed by automated unit tests (`HubTest`, `ParityTest`, `RelayTunnelTest`).

## License

MIT License — see [LICENSE](LICENSE). Bundled Essentials SDK sources are MIT-licensed by Sameera Sandakelum — see [app/src/main/assets/essentials-LICENSE.txt](app/src/main/assets/essentials-LICENSE.txt).
