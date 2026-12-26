# Chunks: compact root headers and control geometry (owner approved, 2026-11-15)

**Binding visual/interaction design.** Applies to persistent four-root footer, the root Transfers and Options screens and compact icon actions. This specification supersedes screenshots or prose requiring a large redundant **Transfers** or **Options** heading below the wordmark or circular Filters/Sort and Batch controls. See [UX](../UX.md), [compact Transfers](TRANSFERS-COMPACT-LIST-FIRST.md), [Options cards](OPTIONS-SOLID-COLOUR-INDEX.md), [Options information architecture](../OPTIONS-INFORMATION-ARCHITECTURE.md) and [WORK-QUEUE](../WORK-QUEUE.md).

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
- Off is left with a neutral thumb; on is right with the applicable contextual accent. Use theme-appropriate contrasting track/thumb/lip colours on dark and coloured surfaces. Preserve position as a non-colour state cue, existing enabled/disabled/pending semantics, accessible switch role, checked state, label, focus and at least 48dp touch target. Reuse the existing shared switch owner or converge affected callers onto one reusable component; do not change settings behavior.
- Verification is proportionate: normal affected compilation and a representative rendering/interaction check, reusing existing functional checks. No dedicated exhaustive switch screenshot matrix, new CI workflow or broad regression campaign for this visual change. Include representative on/off rocker appearances in the existing final v1 visual UI atlas and owner manual UI review, including dark and coloured surfaces where used. Final aesthetic acceptance is deferred to that review; implementation and acceptance are not claimed by this specification.

## App-wide value sliders — matching soft asymmetry (owner approved, 2026-12-25)

All app-owned adjustable slider bars (continuous, stepped and range sliders where present) must share the approved rocker visual vocabulary. Use the same softly asymmetric raised block thumb silhouette and shallow darker lip, scaled to suit the slider, rather than a circular thumb. Extend the low, subtly irregular rounded-rectangular track horizontally, retaining gently sloped edges and unequal corner curvature; use contextual accent for the active portion and contrasting neutral treatment for the remainder. Keep per-control geometry stable and thumb position accurately aligned with the represented value, including endpoints and both range handles. Preserve existing value labels, ticks where meaningful, drag/tap behavior, increments, bounds, disabled states, accessible range semantics, keyboard/accessibility adjustment and minimum 48dp touch targets. Reuse shared geometry and slider ownership where practical. This is a presentation change only; passive progress bars and existing segmented progress designs are unaffected.

Apply the same proportionate verification policy as the rocker: affected compilation and representative rendering/interaction checks, no dedicated exhaustive matrix or new CI campaign. Include representative slider appearances in the existing final v1 visual UI atlas and owner manual UI review. Exact slider proportions and contextual colours may be adapted during implementation, subject to owner visual acceptance.

## Individual control variation (owner approved, 2026-12-25)

Switches and adjustable sliders on the same screen must exhibit subtly but visibly different irregularities, like individually moulded pieces from the same design family. Vary corner curvature, edge slopes and slight asymmetry of thumb and track around the approved base geometry. Use a small bounded family of variants or deterministic variation keyed to stable control identity, avoiding obvious repetition among neighboring controls. Preserve each control's own shape across recomposition, navigation, state changes, dragging and theme changes; never regenerate randomly per frame or per render. Maintain consistent nominal dimensions, alignment, travel, lip treatment, contrast, hit targets and accessibility. No exaggerated distortion or hand-drawn wobble. Include neighboring controls in representative atlas captures so the owner can assess the variation during the existing manual review; no dedicated exhaustive variation tests.

## Acceptance

Physical Pixel 6 Pro and 320/412dp captures must show no duplicate **Transfers**/**Options** root heading, no extra blank area, exact selected/unselected footer shape match and two visibly rounded-square toolbar controls. Test all four footer selection states including purple Add, state/focus/TalkBack, large text, long labels, 0/1/many transfer results, active sorting/filters/batch and scrolled screens. Verify the selected visual ring fits the button's actual bounds. Record visual and functional acceptance separately. These documentation changes **do not assert implementation or APK acceptance**.
