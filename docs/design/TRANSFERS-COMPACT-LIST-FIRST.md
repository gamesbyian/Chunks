# Transfers: compact list-first screen (owner-approved binding UI contract, 2026-11-13)

**Owner-approved extension 2027-01-01 (FI13–FI15/FI17):** [direct queue reorder, proactive diagnosis, bulk usability and adaptive layout](../FUNCTIONAL-COMPLETENESS-AND-INTELLIGENT-USABILITY.md) use the existing list/filter/selection and Details owners: explicitly queue-ordered supported scope only, accessible alternatives, compact evidence-based warning/link, long-press/visible selection where appropriate; no new dashboard or replacement of Batch 12 swipe Move/Pin/Remove/Share. Optional wider split-pane presentation shares identity/state and command owner. Compare actual common tasks with equivalent apps, not screenshots.

> **Client naming and summary correction (2026-11-15):** [Client terminology and included scope](CLIENT-TERMINOLOGY-AND-INCLUDED-SCOPE.md) is binding. Replace visible *environment* with *client*, retaining short scope chips **Local** and **Wood**. Summary above rows must say **N clients included** when reporting scope membership, never **N sources/environments excluded**. Inspect/repair the actual count computation rather than merely reversing the label; included clients may be offline/stale but are still selected. Preserve status truth and the All threshold. Supersedes previous count wording.


> **Root geometry update · owner-approved 2026-11-15:** [Compact root headers and control geometry](ROOT-HEADERS-AND-CONTROL-GEOMETRY.md) supersedes item 1 below where it calls for a visible **Transfers heading**: after the chunks. wordmark render the environment chips immediately, without a duplicate root title or dead space. Filters/Sort and Batch icons use matching **rounded-square**, not circular, controls. All four fixed-footer tabs have the same rounded-rectangle shape as their selected highlights, Add included. Preserve 48dp taps and existing functionality.


> **Historical owner card composition (2026-12-26; superseded for collapsed cards by Batch 10 and Batch 11):** progress, rates and expanded controls now span the card beneath the artwork; see the [updated geometry](TRANSFER-ARTWORK-ASPECT-RATIOS.md#compact-list-geometry). This supersedes "entirely to its right" in the next note.


> **Owner artwork/card-geometry refinement (2026-11-16):** [Category-specific artwork aspect ratios](TRANSFER-ARTWORK-ASPECT-RATIOS.md) now requires height-led artwork nearly filling each transfer card's inner height, with every text/status/progress element entirely to its right. The artwork-to-text gap stays consistent but text-column x-position varies naturally with native artwork aspect ratio; limit extreme widths responsively. The prior tiny bounded thumbnail-slot guidance is superseded. The canonical Combined-derived card change is merged as [#1793](https://github.com/gamesbyian/Chunks/pull/1793); standalone Local/rTorrent parity remains in [#1794](https://github.com/gamesbyian/Chunks/pull/1794) pending CI, and the existing artwork-size preference is being updated in [#1795](https://github.com/gamesbyian/Chunks/pull/1795). Installed physical Pixel experience acceptance is still pending.

> **Owner artwork correction (2026-11-15):** Replace square-only movie/TV thumbnail expectations with the [category-specific artwork aspect-ratio contract](TRANSFER-ARTWORK-ASPECT-RATIOS.md). Movies and TV default to vertical 2:3 posters, music/audiobooks/software to square, books/comics 2:3 and magazines 3:4. Preserve actual aspect ratio and compact, capped row height; do not enlarge all rows or crop posters to squares. Keep manual overrides. This supersedes older video-square targets.


**Status:** owner-approved target. Current canonical browser exists; verify exact scope/navigation and coordinated visual acceptance separately. See the [current variant reconciliation](../audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md#december-22-post-semantic-reconciliation--exact-client-variants-and-dispatch-residuals). Historical coordinated Transfers presentation PR scope (not a current branch assignment): exact shared rail/dot/label hue, per-client count chips, 4+ All threshold, header live totals, colour preference controls moved to Connections and Options, old bottom chooser/scope/totals removed. **Merged:** [PR #1703](https://github.com/gamesbyian/Chunks/pull/1703) places flexible Search beside 48dp Filters/Sort and Batch disclosure icons, retains the existing safety-gated panels, and moves nondefault-view descriptions inside Filters. Exact-head JVM foundation, R8, native Add, Android 10 Downloads, two-real-server and lifecycle checks passed before merge. Pixel physical visual acceptance is still required. **Still pending:** review of remaining redundant bottom diagnostic prose, full device/accessibility visual acceptance and installed multi-profile/colour-off verification. A committed UI slice is not proof of installed/owner acceptance. This is a design/specification, not evidence that the APK already behaves this way. Applies to the single canonical Transfers browser in All, Local and named-remote scopes. [UX](../UX.md), [unified environments](../UNIFIED-ENVIRONMENTS.md), [Options](../OPTIONS-INFORMATION-ARCHITECTURE.md), [feature experience contract](../FEATURE-EXPERIENCE-CONTRACT.md), [work queue](../WORK-QUEUE.md) and [coverage](../SPEC-COVERAGE.md) inherit this placement contract.

## Batch 11 visual refinements (owner approved 2026-12-31)

**Status: implemented in source in [#4855](https://github.com/gamesbyian/Chunks/pull/4855); focused evidence recorded, owner handset acceptance outstanding.** Applies to the shared canonical transfer list across Local, All and named-client scopes. Preserve Batch 10 behavior and appearance except for the specific owner-approved changes below.

- **Uniform artwork-bearing collapsed cards (item 2):** follow the [two-line baseline and bottom-only spare space rule](TRANSFER-ARTWORK-ASPECT-RATIOS.md#compact-list-geometry). Keep the left artwork column above the rule; right-column title, progress and status/speeds/ratio stay grouped at the top. One-line titles do not resize the image or introduce an empty line above the statistics. Details below the rule is unchanged.
- **External card spacing (item 4):** halve (approximately 50% of the implemented Batch 10 values) the external horizontal inset from the left and right screen/scrollable content edges and vertical separation between consecutive transfer cards, including equivalent outer card-list top/bottom margins where applicable. Measure effective spacing, accounting for list/item padding rather than multiplying redundant margin owners. Preserve existing internal card padding, per-transfer silhouettes, artwork-to-text gap, stripe, independent Details line, swipe areas, accessibility targets and card contents. Leave header/footer dimensions and their own insets unchanged; do not narrow the Options cards or footer to match this new Transfers-only inset. Respect system safe insets, scrollbar/gesture reachability and scroll position.
- **Shallower asymmetric viewport corners (item 5):** use the shared [scrolling viewport mask contract](../UX.md#batch-11-scrollable-viewport-masks). This is a change to the fixed mask geometry, not the card corner shape or list layout.

- **Shared summary with Details (item 6):** the canonical card's core title/progress/percentage/status/client/speeds/ratio treatment is also the reference for the full Details header in poster, banner and no-art layouts. Reuse real common presentation components and formatting; preserve existing list-only affordances/preferences and responsive accessibility. [Shared summary and comparative acceptance](TRANSFER-DETAILS-UNIFIED-IDENTITY.md#batch-11-shared-transfer-summary).

## Information hierarchy (top to bottom)

1. Existing compact Chunks wordmark and **Transfers** heading without dashboard-like dead space. Do not add a welcome hero when real transfers exist.
2. A **single compact horizontal environment-selector row** of accessible selectable chips. Display **Local (N)** and each user-assigned remote name with count, e.g. **Wood (151)**. Names and counts are live; counts are total transfers known to that environment, not narrowed by current text search/status filters. Distinguish unavailable/stale inventory: do not represent cached counts as currently live or zero out unknown counts. Keep selection recognizable independently of hue.
3. A **single row** containing a flexible name/hash Search field plus small icon controls for **Filters / Sort** and **Batch tools**. Both functions remain fully usable via accessible menus/sheets; no permanent oversized Filters or Batch Tools buttons. Search and filters must remain distinct operations even if launched from one combined filter/sort affordance; preserve existing sort keys, status filters, selection and bulk safety gates. Icon hit areas >= 48dp, visible keyboard focus, TalkBack labels/actions/states. At Pixel 6 Pro widths, do not force these controls into a second line. At accessibility text sizes, adapt without loss of operation.
4. **One small, immediately visible summary line ABOVE the first transfer card** showing count for the current visible result set and aggregate live download/upload speeds for the selected environment scope. Suggested: `49 transfers · ↓ 0 B/s · ↑ 664.5 KiB/s`. Keep names/count/units localizable; handle 0, loading, stale and disconnected cases without invented live activity. An All/multi-scope total deduplicates no jobs merely because hashes match: job identities include environment. Individual chip counts do not change with search/status filtering.
5. **Canonical compact transfer cards**, consecutive in one scrollable list and with the existing Details/expansion/verified action model. Preserve artwork, progress, per-job rate/ratio, source identification where needed, source-account authority and touch access. The final transfer is the end of the list, not the beginning of a secondary dashboard.
6. Existing always-present **one-row four-root footer**: Transfers, + Add, Connections, Options.

## Toolbar implementation and interaction contract

The search field stays editable and keeps its own explicit Clear action and IME focus. Two adjacent, fully labeled 48dp icon controls expose **Filters and sort** and **Batch tools**. Both are disclosures, not actions that can submit a transfer command. Their Expanded/Collapsed state is spoken independently; an active filter/sort is indicated without relying on colour. All existing filtering, grouping, sorting, exact-key batch confirmation, and refusal pathways remain inside those disclosures. At 320dp with 200% font scale, no button may become an off-screen horizontal target, and the source search must remain operable.

The default list omits repeated Viewing/filter-help paragraphs and oversized reset CTAs. Nondefault scope/filter details and Reset to all move into Filters; the empty-filtered state must retain a discoverable independent recovery path. Do not suppress genuine offline/locked/incomplete source warnings or invent a live aggregate rate from stale inputs.

**Filters and sort → Transfer row display** saves text-only density and the optional exact size, connected peer count and added date for the combined list. The fields use existing observations and display unavailable values explicitly. Under [Batch 11 item 7](TRANSFER-DETAILS-UNIFIED-IDENTITY.md#batch-11-original-name-and-supplementary-statistics), connected peers are excluded from the default collapsed core summary but remain available via that existing opt-in setting; expanded cards and Details surface supplementary connected peers, size, date, uploaded bytes and supported live ETA with consistent formatting, without duplicate statistics when optional fields are enabled. Preserve saved choices, true zero vs unreported/stale values and existing observation cadence. Old saved views keep their existing default rows, scope, filters and grouping. Presentation changes have no effect on engine queues or transfer actions. The same disclosure has **Saved views** for up to 12 named combinations of client scope, filters, sorting, grouping and row display. The user explicitly chooses a view to apply it. Search text is excluded and applying a named view clears the search field.

## Environment scope behavior

- Count **configured environments including Local** for the visibility threshold, not online-only or nonempty environments. Local is included even if its engine is currently unavailable/offline. Remote profiles retain their order/identity through disconnect and reconnect.
- **1, 2, or 3 configured environments:** show only their individual chips; **do not show All**. **4+ configured environments:** additionally show **All** (without a bracketed count), alongside individual chips. Horizontal scrolling with legible labels and an apparent scroll affordance is allowed and preferable to squashed chips.
- Each individual chip shows `Name (N)`; **All** never shows brackets or count. Scope availability must never be inferred from count zero. Labels must not say `On this device`, `Only this device`, `Only connected server`, or expose raw endpoint addresses as routine selector copy.
- **Default scope is combined/all environments**, including with <=3 configured and no visible All chip. Keep combined scope accessible with <=3 via a clear reversible multi-select model: tapping an individual chip toggles inclusion and selected chips indicate all included; selecting the last deselected chip returns to combined. Prevent an empty selection (reject a would-be last deselection or restore All with explicit feedback). When 4+, All chooses all; individual chip selections may still represent any nonempty subset. Preserve selected subset across navigation as existing contracts require.
- Counts come from the canonical environment inventories, remain stable under search, sort and view filters, and refresh when inventories change. Offline/stale/unknown environments show an honest state (e.g. `Wood (151)` with stale/offline semantics or `Wood (—)` if count unknown), not a fabricated accurate number. The summary rate is aggregated only from known live active data within the selected scope; never include offscreen/unselected environments just because they exist.
- No selector action changes an Add destination, authenticates a profile, unlocks a locked source or grants transfer mutation authority. Keep exact environment/account/infohash attribution and per-action capability gates.

## Remove from Transfers (relocate only where useful)

- Remove the **bottom-of-list live-total** readout and move its compact count and aggregate-speed information into the summary above the first row. Do not duplicate it at the bottom.
- Remove persistent **Environment colours…** from Transfers, the **Only this device / Only connected server** big buttons, **Open device transfer controls** dashboard CTA, and the floating up-arrow used for that obsolete dashboard section. Retain legitimate local engine controls under the appropriate Local environment/device settings route, reachable from Connections or Options, not a footer dashboard.
- Remove verbose `Viewing: Server · Name · host/path · All transfers` banners, `Show all transfers` full-width CTA, `New downloads may be hidden…` explanation and similar filter-help prose from the default view. Existing filter clear/reset remains available inside Filters with meaningful active-filter indicators and an accessible empty-filtered state.
- Remove redundant status blocks that repeat transfer-card data outside the cards. Do not remove necessary progress, safety, error, empty/offline or action feedback.
- Preserve permanent footer navigation. No new top-level destination.

## Colour ownership

- Each **remote connection's configuration** in Connections (and the same configuration authority reached from Options > Connections) exposes **Environment colour** palette choice and **Restore automatic colour**. The Local environment has equivalent settings through Local/device configuration in Connections/Options.
- **Options > Appearance & accessibility** exposes one persistent global **Show environment colours** switch, **enabled by default**. Turning it off suppresses environment-derived colours across selector chips, transfer rails/source labels and applicable app surfaces, while keeping semantic progress/success/warning colours and selected/unselected focus states intact. It does not erase per-environment colour selections. Re-enable restores choices unchanged. No second independent colour storage.
- Hide the old standalone Transfers `Environment colours…` action. Never rely exclusively on colour to convey environment, selection, availability or authorized source.

## Visual/interaction acceptance

- Review on the owner's Pixel 6 Pro with the approved visual references and real rendered screenshots, including start/top, scrolled end/bottom and the fixed footer. Verify first card is high above the fold and no explanatory blocks or large controls intervene.
- Configure Local-only; Local+one; Local+two; Local+three; and more remotes. Confirm **All absent for counts 1–3 and present at 4+**, never numbered; chip brackets show per-environment inventory; overflow works; All/multi-selection retains a nonempty usable combined view.
- Exercise nonzero/zero inventories, stale/offline reconnection, same hash on multiple environments, active search/status filters and clear/reset, sort, batch mode, and changing inventory. Summary count and rates must correspond to actual scope, filter semantics and live data, not text copied from one card.
- Confirm per-profile colour edit and restore, Local colour edit, global off/on preserving selections and contrast; verify TalkBack, keyboard/focus, IME, large text, tappable >=48dp controls, and expanded transfer/Details navigation.
- **Documentation-only change:** run documentation/static validation only when appropriate; do not trigger emulator/native integration builds just to change this specification. Capture behavioral and visual acceptance separately when implementation lands.

### Batch 11 visual acceptance

- Render consecutive ordinary collapsed cards with comparable 2:3 posters and one- versus two-line titles in the same settings and viewport: measure equal poster dimensions and card/content height, top-aligned right-column title/progress/statistics with the one-line spare space only below statistics and above the rule, unchanged Details row and stable layout through refresh/artwork loading. Include square/unusual aspect ratios, no artwork, larger-artwork preference, long translations/200% font and narrow 320dp/412dp widths; allow necessary growth without overlap/truncation beyond the existing intentional title policy. Preserve expanded/swiped states and touch/keyboard/TalkBack access.
- Compare before/after representative native Transfers layouts against the implemented Batch 10 baseline: external side insets and inter-card gap approximately half, internal padding and artwork gap unchanged, no overlap, stripe clipping or loss of content/gesture access. Check first/last items, header/footer alignment, safe insets, selection/swipe/expanded/Details entry and scroll continuity. Test both themes, ordinary and large text, and relevant Local/remote/combined scopes. Verify [fixed viewport mask acceptance](../UX.md#batch-11-scrollable-viewport-masks) independently; owner handset visual review remains separate.

## Wireframe (logical order only)

```text
chunks.
Transfers
[ Local (3) ] [ Wood (151) ]               // <=3 envs: no All
[ Search names or hashes ... ] [filter/sort] [batch]
49 transfers · ↓ 0 B/s · ↑ 664.5 KiB/s
┌ Transfer card / Details ┐
├ Transfer card / Details ┤
└ ...                     ┘
[Transfers] [+ Add] [Connections] [Options]

4+ environments:
[ All ] [ Local (3) ] [ Wood (151) ] [ Other (N) ] ...  ↔
```

Numbers above are illustrative, never hardcoded. The reference is about *hierarchy and placement*, not exact pixels.

## Batch 12 swipe action grid

**Owner approved 2027-01-01, item 5; implemented in source 2027-01-01 ([result](#batch-12-swipe-action-grid-result)); the owner's handset check is outstanding.** The owner handset screenshot shows the existing horizontal Move, Remove, Share swipe panel. Replace it with four compact equally sized, moulded chunk controls in a two-column, two-row grid, reading order:

| | |
|---|---|
| Move | Pin (or Unpin) |
| Remove | Share |

- Use the existing shared swipe-reveal owner for canonical transfer cards in Local, named remote and combined scopes, whether collapsed or expanded, without adding permanent expanded-card controls. Use existing icons and semantic colours for Move (cyan), Remove (fuchsia) and Share (blue); use a distinct theme-compatible pin treatment, readable pin/unpin icon and label reflecting the actual current pinned state (not colour alone). Preserve independent card-body expansion and Details entry; swiping reveals controls only and never performs any action. Keep the normal non-swiped card dimensions, list spacing, artwork and footer unchanged. Fit the grid within the revealed card area with balanced consistent spacing and a narrower two-column reveal rather than exposing three columns; do not reserve empty action space in unswiped cards. Preserve 48dp-class targets, legible labels, adaptive sizing/wrapping at large text/narrow widths; allow necessary accessible accommodation rather than clipping controls or falling back to a 1×4 row. No unrelated list layout changes.
- Pin/Unpin toggles only the exact selected transfer's existing pin state, using the same owner, presentation state, persistence/sort/filter behavior as Details (see [compact Details pin](TRANSFER-DETAILS-UNIFIED-IDENTITY.md#batch-12-compact-media-identity)). Reflect the observed committed state promptly in the label/icon and list; if the existing sort/filter repositions or removes the transfer from the view, close/reset the stale swipe target and preserve normal list continuity, never apply an action to a different row. No new server mutation, artwork pin, duplicate setting or new pin semantics. Keep a labeled accessible non-gesture Pin/Unpin action alongside existing card accessibility actions and the Details alternative.
- Existing Move and Share open their same authorized focused flows. Initial Remove opens the existing in-place two-choice removal controls, **Remove** (fuchsia) and **Remove + data** (yellow), with equal dimensions and Cancel; adapt them to the same revealed footprint without the ordinary grid forcing additional vertical list displacement, expansion, or target movement while checking eligibility. Preserve existing pending/unavailable feedback and timely bounded precheck; no relaxed destructive verification or implicit deletion. Cancel restores the four-control grid (including current Pin/Unpin state); closing the swipe or tapping elsewhere dismisses safely. Retain existing identity/permission, bystander, source-data and uncertain-result rules.
- Preserve localization and fixed irregular chunk geometry, theme contrast, existing swipe gesture behavior and stable list scrolling; non-gesture access to all four operations must remain. Avoid parallel swipe managers, pin stores or competing removal implementations.

### Batch 12 swipe action grid acceptance

- Native-render ordinary Local and remote/combined transfer cards in both themes, collapsed and expanded, pinned and unpinned, actual artwork and no artwork. Verify row-major 2×2 order Move/Pin, Remove/Share; equal dimensions, coherent chunk shapes/colours, readable label/icon, unchanged unswiped geometry, card header/footer and no redundant expanded controls. At 320/412dp and 200% font, long translated/RTL and TalkBack/keyboard states, verify all four targets reachable, appropriate semantic reading order, no clipping/overlap/horizontal scrolling, visible focus and minimum touch target.
- Pin and unpin from swipe for exact registration (including the same torrent on different clients), from Details, and via accessible non-gesture action; verify state synchronization, persistence across recreation and normal sort/filter/reposition behavior without stale row targeting. Swiping/canceling or opening/closing the panel alone never changes pin state or dispatches any operation. Preserve Move and Share journeys and private/unsupported capability handling.
- Open Remove from the grid and check equal in-place keep-data/delete-data controls, fuchsia/yellow and explicitly labeled choices, pending/disabled state without geometry jump, Cancel restoring the same grid, dismiss/close with no mutation, authorized removal paths and directly affected negative safety cases. Repeat taps, switching rows, row updates and scrolling must not misroute operations. Use focused native and interaction checks; handset visual acceptance remains separate.

### Batch 12 swipe action grid result

In source 2027-01-01, first in alpha.9 (run 53226974087, source `1cfe64e`).

- `TransferRowSwipe` shows Move and Pin above Remove and Share in four equal tiles. An ordinary card keeps its height, and at least 56dp of it stays in sight. Where a language or text size would need wider tiles than that, all labels get the largest size that fits.
- Pin acts at once and the tile then says Unpin, with a struck-through pin. It is the same stored pin as in Details (`TransferPins`), kept on this phone; it sends nothing to a client and does not sort or filter the list. Where it can't change, pressing it says why in the Activity Strip.
- Remove's two choices stand where Move and Pin were, and Cancel stands below them, in the same room. So a second tap where Remove was pressed meets Cancel.
- A screen reader has Move, Pin or Unpin, Remove and Share as actions of the card itself.

Evidence is JVM rendering and interaction tests (`TransferRowSwipeTest`, `TransferCardInteractionTest`, `TransferShortcutsTest`), at 100% to 200% text on 320dp. TalkBack and the owner's own view of it are not proven.
