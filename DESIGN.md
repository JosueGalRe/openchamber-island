# OpenChamber Island

1. **Reference.** Native Android Dynamic Island translation of OpenChamber for Droppy.
   Keep music and the camera clear. Essentials owns placement, expansion and gestures.
2. **Hierarchy.** A single compact cell shows the white cube and active count, or the
   raised hand and decision count. The line names the event and project, falling
   back to the machine. Keep the machine name in the expanded header.
   Order: decisions, failure, result, unlock summary, warning, running. No idle badge.
   In Brief, stack OpenChamber (15sp semibold) over the summary (13sp). Scale both with
   the system font setting up to the available width and height.
   Tapping the whole card opens the shared session panel inside Brief.
3. **Material.** Black host; white ink, #B7B7BD secondary, #1C1D1F inset, #242426
   controls. #FFAE58 for requests, #71DEA2 success, #7CC4FF lead updates,
   #FFAAA5 failure, #FFDA70 for an inactivity or command warning. Use symbols
   and labels with colour. Use dark ink on the single warm action.
4. **Type.** System sans, 17sp semibold titles, 15sp body and actions, 13sp context,
   14sp monospace commands. Let commands wrap. Keep the machine visible.
5. **Components.** Setup, compact counter, line, session list, permission, question,
   result and unavailable states. Demo actions never send. Keep feedback in the
   actions' slot. Block duplicate replies and recheck the request before sending.
   Stack the option label and its 13sp secondary description inside one target.
   Keep one-tap answers for single text questions with two to five options.
   Otra respuesta opens the shared editor in place. Show one question at a
   time, with its position, requirements and limits. Use checkboxes for
   multiple picks and radio buttons for single picks. Keep the draft tied
   to the exact request across Anterior and Siguiente. Only Enviar submits
   the draft. Enable the host keyboard while an input is available. On verified
   HTML or unsupported OpenUI pages, explain that a note alone answers the page.
   Leave the full page, secrets and unidentified requests to OpenChamber.
   Keep paragraph breaks in the result without revealing more than the preview.
   In the list, keep session titles on one ellipsized line with elapsed time
   aligned to the right, and move time, pin and stop below the details when
   space is tight. Merge project, machine, model name and healthy machine slots
   onto one ellipsized secondary line (putting unreachable/stale machine status
   ahead of the model in red or yellow), with the measured context percentage
   pinned to the right in monospace beneath the elapsed time so it is never
   truncated. Show a third line only for pending requests, warnings, retries or
   an active tool—omit generic "In progress".
   Pair a yellow warning triangle with the reason (5 min quiet, 10 min command,
   or a tool failing 3+ times in a row).
   Sort active sessions with pending decisions, failures and warnings above
   healthy turns. Show remote machine status beside the machine name (free slots
   or unreachable/refused/needs-update in red) and hide or disable mutating
   actions when the hub cannot hear the machine.
   Show OpenChamber safety-net hold reasons in yellow on held permissions and
   route them to OpenChamber with no quick approval. Show awaiting-approval
   workflows as decisions (Rechazar / Aprobar) and list running workflows below
   active sessions with phase and agent progress.
   Use a 48dp queue action beside the 24dp stop square (red outline, 20% fill)
   for running sessions, opening a dedicated queue composer (`delivery: "queue"`).
   Keep Detener and Cancelar in the confirmation with project, machine and session.
   Keep that turn fixed until the user leaves. Never interrupt from a row tap.
   Separate active sessions and Recent into segmented tabs (Active / Recent)
   when both are non-empty, keeping a small orange indicator on Active if
   decisions are pending while viewing Recent. Paginate long lists in discrete
   full-width pages with 48dp Previous / Next controls below the rows so rows
   are never sliced mid-line. Use the existing success, update and failure
   symbols. Suppress owned child sessions (`operator-child`, `workflow-agent`,
   subagents) from result banners, Recent and unlock recap.
   Show a lead's user-triggered replies in #7CC4FF with the speech bubble and
   Lead update instead of green Done, and keep its autonomous wakes quiet unless
   they fail or ask a question. Show short news banners for limit failovers,
   workflow completions/failures, scheduled task failures and linked pull
   requests. Opening a result pins it; its change count opens a scrollable list
   of paths with additions and deletions. Keep navigation outside live labels.
   On unlock, use a single inset summary with pending requests and completed
   sessions, excluding autonomous lead wakes unless they failed. Let the user
   dismiss it. In Brief, keep a pinned session first even when idle. Give the
   pin its own 48dp target and fill it when selected.
   Show the connection state beneath the summary. Put Focus (with 30-min silence
   toggle) and Quotas at the top of Brief. Group limits by machine and provider
   on a separate page with local reset times. Keep decisions outside Focus
   filters, 30-min silence and collapsed groups.
   Nest agents below their parent with a disclosure and a completed count.
   In a result, open a separate editor for quick replies. Contextual preset
   chips fill the field (omit presets on a non-failed lead update); only Send
   submits. Hide details and actions in private mode.
   In setup, provide an in-app language picker (English default, Spanish
   optional, or System via Android per-app locales), show the active route
   (LAN, Tailscale or Relay) beside the connection status, notification category
   switches, 30-min silence, and Material 3 dialogs for Tailscale and Private
   Relay. Hide addresses in private mode.
6. **Geometry.** Use host camera clearance, padding, outset and corner radius. Start
   around 240dp high; report natural height. Use 8–16dp gaps, 14dp command inset
   corners and pill controls. Use 16dp corners and start alignment for options
   with descriptions. Cap the scroll area dynamically by screen height and host
   chrome, up to 520dp for lists and detail views and up to 480dp for forms and
   text input (floor 240dp). Paginated session lists fit within the cap without
   side controls. When non-paginated content or large font scales still
   overflow, center two icon-only chevrons vertically on the right, each in a
   48dp target with an 8dp gap. Keep both in place and disable the unavailable
   direction. Essentials handles swipes itself and only forwards taps. Never
   truncate an approval.
   Brief owns the background and gestures. In its 64dp wide card,
   center a 32dp status icon beside the text with a 12dp gap and 16dp insets.
   In a square, move the icon above the text and allow two summary lines.
   Keep the card transparent and scroll only inside the opened panel.
7. **Motion.** The host animates its shell. Crossfade local feedback in 150ms with
   system motion scale. No looping effects. Keep the selected decision stable.
   Crossfade activity in place. Update elapsed time only in the open list.
8. **Accessibility.** 48dp minimum action height, text labels, named icon actions,
   font scaling and vertical overflow. Show only generic text during connection
   loss. Clear the provider on screen lock. Hardware cutout and host settings vary.
