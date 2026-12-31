# Chunks: compact root headers and control geometry (owner approved, 2026-11-15)

**Binding visual/interaction design.** Applies to persistent four-root footer, the root Transfers and Options screens and compact icon actions. This specification supersedes screenshots or prose requiring a large redundant **Transfers** or **Options** heading below the wordmark or circular Filters/Sort and Batch controls. See [UX](../UX.md), [compact Transfers](TRANSFERS-COMPACT-LIST-FIRST.md), [Options cards](OPTIONS-SOLID-COLOUR-INDEX.md), [Options information architecture](../OPTIONS-INFORMATION-ARCHITECTURE.md) and [WORK-QUEUE](../WORK-QUEUE.md).

## Batch 10 changes (owner approved 2026-12-29)

These replace conflicting statements below.

- The shared header is 44 dp high, about 80% of its earlier height.
- The scrolling ground of every root screen is one large chunk in the `canvas` role. Its corners and slightly angled edges are fixed masks in the colours of the header and footer.
- Cards, Options categories and the footer share one 16 dp inset. The four footer buttons have equal widths and their own colours: Transfers cyan, Add green, Connections purple, Options amber. **Coloured buttons** and **Highlight active button** are separate choices.
- The Transfers toolbar has a fourth button, the magic pencil that names transfers.

## Headings and information density

- At the root **Transfers** screen, show the **chunks.** wordmark followed directly by the compact environment controls, Search/filter/sort/batch toolbar and the live summary above transfer rows. **Remove the separate Transfers heading.** The selected fixed footer already names the root destination.
- At the root **Options** screen, show **chunks.** followed directly by the Search options field and the eight approved solid-colour category cards. **Remove the separate Options heading** and the excessive space it leaves. Retain the existing filled-card taxonomy and real category headings.
- Preserve meaningful in-screen section titles, connection names, information and nested-screen labels needed for orientation. This rule is for *redundant root names*, not a universal ban on headings. Ensure TalkBack still exposes an accessible root screen name and that screen changes are announced semantically without creating a large visual title.
- Respect system insets, scalable typography, keyboard/IME and sticky footer. Do not introduce extra top empty space when removing a heading.

## Four-root navigation geometry

- Persistent footer buttons **Transfers / + Add / Connections / Options** use the **same rounded-rectangle silhouette** in all states. Match the geometry of the existing more rectangular **selected highlights**, including dimensions, corner radius and outer bounds, on both selected and unselected tabs. This means no pill outline around a rectangular active highlight and no shape/size jump when changing tabs.
- The selected state may change outline thickness/colour, fill and emphasis. The Add destination retains its recognisable purple fill but shares the same fundamental rounded-rectangle geometry. Footer labels, icons, accessibility selection semantics, focus/pressed states and usable minimum touch sizes remain intact.
- Rounded rectangles are the default for navigation and full text actions. **Rounded squares** are used for small icon-only toolbar buttons. Reserve full pill silhouettes for filter/status chips or controls where the capsule shape has an intentional distinct purpose.
- Do not infer selected state from colour only: outline/emphasis and accessible selected semantics continue to distinguish it.

## Transfers toolbar

- The two adjacent icon-only **Filters/Sort** and **Batch tools** controls become **rounded squares** instead of circles, with the same width, height, corner radius and stroke vocabulary; align with the flexible Search field. Preserve existing disclosure logic, icon identities, accessible names, active-filter indicators, focus and minimum **48dp hit targets**.
- Keep the search + buttons on one compact row at normal Pixel 6 Pro font size. At 320dp / 200% fonts, adapt safely rather than clipping icons or reducing targets; retain usability for both controls and editable search.
- Maintain all existing filter, sort, bulk operations and authorization/safety semantics. This is a geometric/presentation change, not a new interaction route or button functionality.


## App-wide boolean switches — Soft asymmetry rocker (owner approved, 2026-12-25)

Use the shared Chunks rocker for app-owned boolean switches throughout v1, including settings rows and coloured cards. This supersedes conventional circular thumbs and capsule tracks for boolean switches only; existing chips, checkboxes, navigation and other control contracts remain unchanged.

- The approved option A is a softly irregular, raised rectangular moving block on a low, subtly asymmetric track. Uneven corner curvature, gently sloping edges and a shallow lower lip give it a moulded, tactile appearance. Keep the visual vocabulary consistent, but vary the precise silhouette subtly between individual controls, as specified below.
- Reference geometry (SVG path coordinates, scalable proportionally; illustrative viewBox 0 0 116 65): track `M10 14 L104 13 Q115 13 115 25 L113 43 Q113 54 102 54 L11 53 Q0 52 0 41 L1 25 Q1 15 10 14Z`; thumb `M10 1 Q28 -1 43 4 Q50 6 50 17 L48 43 Q47 53 37 54 L12 52 Q1 52 1 41 L3 12 Q3 3 10 1 Z`. Thumb origin (0,3) off and (63,3) on; repeat thumb silhouette 4 units lower in a darker tone for the shallow lip. These are the approved base prototype proportions, not fixed dp dimensions or a mandatory identical silhouette for every instance.
- Off is left with a neutral thumb; on is right with the applicable contextual accent. Use theme-appropriate thumb/lip colours and the independent neutral track treatment specified below. Preserve position as a non-colour state cue, existing enabled/disabled/pending semantics, accessible switch role, checked state, label, focus and at least 48dp touch target. Reuse the existing shared switch owner or converge affected callers onto one reusable component; do not change settings behavior.
- Verification is proportionate: normal affected compilation and a representative rendering/interaction check, reusing existing functional checks. No dedicated exhaustive switch screenshot matrix, new CI workflow or broad regression campaign for this visual change. Include representative on/off rocker appearances in the existing final v1 visual UI atlas and owner manual UI review, including dark and coloured surfaces where used. Final aesthetic acceptance is deferred to that review; implementation and acceptance are not claimed by this specification.

## App-wide value sliders — matching soft asymmetry (owner approved, 2026-12-25)

All app-owned adjustable slider bars (continuous, stepped and range sliders where present) must share the approved rocker visual vocabulary. Use the same softly asymmetric raised block thumb silhouette and shallow darker lip, scaled to suit the slider, rather than a circular thumb. Extend the low, subtly irregular rounded-rectangular track horizontally, retaining gently sloped edges and unequal corner curvature; use the independent neutral track treatment specified below for both filled and unfilled portions. Keep per-control geometry stable and thumb position accurately aligned with the represented value, including endpoints and both range handles. Preserve existing value labels, ticks where meaningful, drag/tap behavior, increments, bounds, disabled states, accessible range semantics, keyboard/accessibility adjustment and minimum 48dp touch targets. Reuse shared geometry and slider ownership where practical. This is a presentation change only; passive progress bars and existing segmented progress designs are unaffected.

Apply the same proportionate verification policy as the rocker: affected compilation and representative rendering/interaction checks, no dedicated exhaustive matrix or new CI campaign. Include representative slider appearances in the existing final v1 visual UI atlas and owner manual UI review. Exact slider proportions and contextual colours may be adapted during implementation, subject to owner visual acceptance.

## Individual control variation (owner approved, 2026-12-25)

Switches and adjustable sliders on the same screen must exhibit subtly but visibly different irregularities, like individually moulded pieces from the same design family. Vary corner curvature, edge slopes and slight asymmetry of thumb and track around the approved base geometry. Use a small bounded family of variants or deterministic variation keyed to stable control identity, avoiding obvious repetition among neighboring controls. Preserve each control's own shape across recomposition, navigation, state changes, dragging and theme changes; never regenerate randomly per frame or per render. Maintain consistent nominal dimensions, alignment, travel, lip treatment, contrast, hit targets and accessibility. No exaggerated distortion or hand-drawn wobble. Include neighboring controls in representative atlas captures so the owner can assess the variation during the existing manual review; no dedicated exhaustive variation tests.

## Piece-map chunks (owner direction, 2026-12-25)

Apply the same soft-asymmetry design family to the visual piece/payload map required by [F04.14](../FILES-PROTOCOL-AND-DIAGNOSTICS.md). Keep the orderly grid and consistent nominal square cell bounds/gutters, but render each cell as a subtly individually irregular tile with varied corner curvature and very slight edge-angle deviations. Owner clarification: retain straight horizontal and vertical side segments between rounded corners, with no waves, dents, bulges or intermediate bends. Corner curvature may vary noticeably, but every corner must remain visibly soft and rounded, including the tightest corners; prohibit pointed or near-sharp corners. As an illustrative starting bound, use a minimum corner rounding of roughly 20% of the shorter cell dimension, adapting to the actual rendered geometry while retaining straight side segments. Side angles must remain close to the nominal grid axes and the overall grid must read as orderly, not chaotic. Use bounded deterministic variants keyed to stable piece or aggregate-cell identity; shapes must not change merely because status, refresh, theme or recomposition changes. Preserve accurate piece ordering, aggregation/resolution disclosure, state distinctions, legends, contrast, accessibility and unsupported/unknown handling. Use efficient batched drawing and cached/reusable geometry; no per-piece UI nodes or expensive per-frame path generation. Exact variation and colours remain subject to owner visual review. Include representative piece-map captures in the existing final v1 atlas; ordinary affected compilation and representative rendering checks suffice for this styling change, with no new exhaustive visual test campaign. Existing diagnostic functional acceptance remains unchanged.

## Switch blocks level with their tracks (owner, 2026-12-28)

A switch's block stands level with its track. The offset comes from the middles of that switch's own two outlines (`MouldedShapes.levelTop`), so it holds for every irregular shape and at every density. The shallow lower lip is not counted: it is the block's shadow side. Sliders are unchanged.

## Switch and slider endpoint occlusion (owner approved, 2026-12-25)

At either endpoint of travel, the moving chunk must fully obscure the corresponding outer end of its track, including the rounded corners and any track outline. No exposed sliver may protrude beside the thumb on the outward-facing side. A slight thumb overhang is preferable to a visible track end. Apply to both switch states and minimum/maximum slider positions (including applicable range handles), across all individual shape variants. Adjust the visual travel bounds, track inset or geometry as needed; the earlier illustrative prototype coordinates are subordinate to this requirement. Preserve accurate logical values, touch targets, layout bounds, accessibility and smooth travel. Assess representative endpoints during the existing manual visual review; no dedicated exhaustive testing campaign.

## Independent neutral track colours (owner approved, 2026-12-25)

Switch and slider tracks have their own consistent, theme/surface-relative neutral colour, subtly contrasting with the active colour scheme's background. Never derive track colour or tint from the moving chunk's accent colour. Switch track colour remains the same in on and off states. Slider filled track is slightly darker than its unfilled track, using two closely related neutral shades in both light and dark schemes; no accent-coloured fill. Apply to range sliders as applicable. The thumb retains its existing contextual accent and state treatment. Maintain sufficient visual distinction and accessibility, including disabled/focus states; exact neutral tokens may be selected during implementation and reviewed in the existing visual atlas. This supersedes any earlier accent-matched track or slider-fill direction. No new exhaustive testing requirement.

## Stable control and transfer-specific piece geometry (owner approved, 2026-12-25)

Switches and sliders use stable semantic control identities independent of device, installation, session and theme: the same option has the same underlying shape across devices. Piece maps deliberately differ: each transfer has its own stable arrangement of tile shapes, distinct from other transfers even with identical piece counts. Derive or persist a stable transfer-specific geometry seed using the existing durable transfer identity, combined with piece index or aggregate range identity. Preserve the arrangement across app restarts, navigation, refreshes, status changes, renames and other changes that preserve transfer identity. Responsive layout or sampling may change cell placement or grouping but must not randomly regenerate underlying geometry. Deterministic regeneration is equivalent to storing generated shapes if it reproduces the same arrangement; do not introduce a per-piece persistence burden. Preserve seed/geometry version continuity for existing transfers when changing implementation. Never use transient list positions, render-time randomness or mutable display names as identity. This is visual styling only and adds no exhaustive test campaign; assess representative distinct and stable maps in the existing owner review.

## Piece-map cell proportions (owner approved, 2026-12-25)

Piece-map chunks must be very close to square, with nominal 1:1 cell proportions and only slight width/height variation from the approved soft asymmetry. No elongated rectangles, horizontally or vertically. Adapt column count, row count, spacing or disclosed aggregation to available space rather than stretching cells to fill the panel. Preserve near-square proportions across screen sizes, orientations and map resolutions. Assess in the existing manual visual review; no additional exhaustive testing.

## Moulded buttons (owner direction, 2026-12-27)

Buttons belong to the same family as the switches, sliders, progress bars and piece maps: four soft, slightly different corners joined by straight sides that lean very little.

- `MouldedShape` draws every framed outline from the shared `MouldedShapes` geometry. `ChunksMoulds` holds every tunable value, one entry per kind of thing.
- The outline always stays inside the button's own bounds. Size, alignment, colours, icons, states and touch targets do not change.
- A button's shape comes from what it is for, never from its words or state. Ordinary buttons take it from their place in the code. Tiles and footer tabs name their use, so Start and Stop share one shape. A shape is the same on every device and in every session. An app update that moves an ordinary button in the code may change its shape.
- Primary, tonal, outlined and destructive buttons, action tiles, footer tabs, toolbar buttons and dialog actions are included. Text buttons have no visible outline. Chips, icon-only buttons, switches and sliders keep their own geometry.

### Cards, artwork, choices and text fields (2026-12-28)

- **Transfer cards** vary very little, and each transfer always has the same card, collapsed, expanded or swiped. **Every card's left edge is perfectly straight and at the same position.** Only the roundness of its two left corners may differ. The client's colour is a band of constant width with a straight inner edge, clipped by the card's own outline.
- **Artwork** varies a little more. A transfer's list artwork and its Details banner have separate shapes, both kept when the image is replaced. The banner varies in its corners; its long edges stay almost level. Only the image's boundary is clipped. Its proportions and crop do not change.
- **Checkboxes** are recognisably square and **radio buttons** recognisably round. Each has a fixed shape for its use. Their size, states, contrast, touch targets and spoken roles are the ordinary ones.
- **Text fields** and framed panels vary only slightly, with nearly straight edges. The outline does not change with focus, typing, errors or being disabled. Labels, padding, icons and heights are unchanged.
- A shape is never taken from words, state, list position or a random number.

## Acceptance

Physical Pixel 6 Pro and 320/412dp captures must show no duplicate **Transfers**/**Options** root heading, no extra blank area, exact selected/unselected footer shape match and two visibly rounded-square toolbar controls. Test all four footer selection states including purple Add, state/focus/TalkBack, large text, long labels, 0/1/many transfer results, active sorting/filters/batch and scrolled screens. Verify the selected visual ring fits the button's actual bounds. Record visual and functional acceptance separately. These documentation changes **do not assert implementation or APK acceptance**.
