# Native interface design

This is a preservation redesign of a research instrument: capture paired CSI
and video, then manage the resulting card files. The taste skill's native-mobile
exclusion is respected; web heroes, photography, scroll animation and marketing
patterns are not relevant to these screens.

The previous interface used a pale teal canvas, system sans, boxed receiver
paragraphs and no navigation. Preserve its teal identity, native camera preview,
collector uptime overlay and Start/Stop session behavior. Retire oversized
status paragraphs, unlabelled fields and connection settings competing with the
primary recording action.

Design variance 4, motion intensity 1, visual density 6. All motion is native touch
feedback; there are no repeating animations. Official Material Components for
Android supplies controls, fields, dialogs and accessible interaction states.

Light tokens: canvas #EEF2F4, surface #FAFCFD, ink #203039, muted #51616B,
accent #176B65, outline #CCD7DC. Dark equivalents are #152027,#1E2D35,#E5ECEF,
#ABBCC5,#82C7BD,#3B505A. Semantic error red is separate from the single teal accent.
Titles use system sans-serif-medium, body sans-serif, timestamps/data monospace.
Controls use 12dp radii, panels 16dp. Visible form labels and clear stateful button
names take precedence over decoration.

Collection has one camera/session column and one scrolling receiver column in
landscape. Portrait stacks them. Short screens hide the extra app header and the
disabled optional label during a session, keeping the preview and Stop visible.
The SD window uses a path header, folder actions and a recycled list; compact
landscape removes duplicate headings and places transfer feedback horizontally.

The characteristic element is the real collector time on the video preview,
paired with live receiver health and explicit collection/storage state. No fake
metrics, photographs, generic product imagery or decorative status indicators.

Preflight: one palette/theme across screens; light/dark contrast; labelled input;
48dp actions; loading/empty/error states; confirmed destructive operations;
compact orientation layouts; camera instance continuity; no UI-thread network
I/O; no file work during CSI collection. Web-only skill checks are inapplicable.
