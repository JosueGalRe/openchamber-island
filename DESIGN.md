# OpenChamber Island

1. **Reference.** Native translation of the Pixel mockup and OpenChamber for Droppy.
   Keep music and the camera clear. Essentials owns placement, expansion and gestures.
2. **Hierarchy.** A single compact cell shows the white cube and active count, or the
   raised hand and decision count. The line names the event and project, falling
   back to the machine. Keep the machine name in the expanded header.
   Order: decisions, failure, result, running. No idle badge. Show a summary in Brief.
3. **Material.** Black host; white ink, #B7B7BD secondary, #1C1D1F inset, #242426
   controls. #FFAE58 for requests, #71DEA2 success, #FFAAA5 failure. Use symbols
   and labels with colour. Use dark ink on the single warm action.
4. **Type.** System sans, 17sp semibold titles, 15sp body and actions, 13sp context,
   14sp monospace commands. Let commands wrap. Keep the machine visible.
5. **Components.** Setup, compact counter, line, session list, permission, question,
   result and unavailable states. Demo actions never send. Keep feedback in the
   actions' slot. Block duplicate replies and recheck the request before sending.
   Stack the option label and its 13sp secondary description inside one target.
   Offer a text action to open the session for custom answers when allowed.
   Keep paragraph breaks in the result without revealing more than the preview.
6. **Geometry.** Use host camera clearance, padding, outset and corner radius. Start
   around 240dp high; report natural height. Use 8–16dp gaps, 14dp command inset
   corners and pill controls. Use 16dp corners and start alignment for options
   with descriptions. Cap the scroll area at 480dp for questions and 390dp
   elsewhere. On overflow, keep 48dp scroll controls below it: Essentials
   handles swipes itself and only forwards taps. Never truncate an approval.
7. **Motion.** The host animates its shell. Crossfade local feedback in 150ms with
   system motion scale. No looping effects. Keep the selected decision stable.
8. **Accessibility.** 48dp minimum action height, text labels, named icon actions,
   font scaling and vertical overflow. Show only generic text during connection
   loss. Clear the provider on screen lock. Hardware cutout and host settings vary.
