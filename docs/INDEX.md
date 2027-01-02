# Chunks documentation index

**Owner-approved newcomer usability (2027-01-01):** [newcomer usability standard](NEWCOMER-USABILITY.md) specifies N1–N8, NU01 optional real example, NT01–NT10 measurable acceptance and a bounded human-evaluation protocol. Use alongside existing FI/UX and source-specific contracts; research rationale and source links are in the same document. Implementation remains separately dispatched.

**Current progress measurement:** [expanded functional baseline E2](audits/V1-COMPLETION-REGISTER.md#expanded-functional-completion-baseline-2027-01-01) and `python3 tools/v1_functional_progress.py` report overall, FI-only, all-added and historical functional coverage with acceptance open separately; one canonical register and existing release scope.

**Owner-approved 2027-01-01:** [Functional completeness and intelligent usability expansion](FUNCTIONAL-COMPLETENESS-AND-INTELLIGENT-USABILITY.md) (FI01–FI18, including concrete acceptance criteria); [decision](DECISIONS.md#d-functional-completeness-and-intelligent-usability-20270101) and [ordered proposed implementation](WORK-QUEUE.md#functional-completeness-and-intelligent-usability-expansion-2027-01-01). Read only assigned slices and linked existing feature contracts; no separate work queue.

**Start:** [AGENTS](../AGENTS.md) → [active work queue](WORK-QUEUE.md) → [development handoff](DEVELOPMENT-HANDOFF.md) as needed. The [canonical outcome register](audits/V1-COMPLETION-REGISTER.md) owns functional status and scoring. Historical plans and evidence are reference material, not active assignments.

**Owner-approved app-wide copyability (2026-12-07):** [Text selection and copying](TEXT-SELECTION-AND-COPYING.md) governs native selection of informational text, exact-value copying, contextual Select text mode, privacy and accessibility. C1 is binding within the unified Android product completion gate. Its functional and accessibility gates apply to the eligible screens it covers.

**2026-12-07 adopted protocol and client capabilities:** [BitTorrent protocol and client expansion](PROTOCOL-AND-CLIENT-EXPANSION.md) is the normative contract for v2/hybrid identity and verification, swarm merging, and additional remote adapter onboarding. Preserve established-client correctness; all adopted capabilities belong to the same goal and capability qualification applies to each. The [work queue](WORK-QUEUE.md) sets execution order.

> **Universal Add client parity:** [One shared Add UX, architecture, status model and acceptance plan](design/UNIVERSAL-ADD-CLIENT-PARITY.md) governs the shared submission authority, navigation continuity and per-client capability behavior. Use [WORK-QUEUE](WORK-QUEUE.md) and [SPEC-COVERAGE](SPEC-COVERAGE.md) for remaining implementation and acceptance obligations.

**Owner-approved language packs (2026-12-31):** [Community language packs and application localization](LANGUAGE-PACKS.md) is the normative import/export, language selection, translator catalog and acceptance contract. Implemented in source with focused automated evidence; [what is outstanding](LANGUAGE-PACKS.md#implementation-and-evidence-2026-12-31) includes the handset pass. [Pack format](LANGUAGE-PACK-FORMAT.md) is for people who write packs.

**Owner-approved AYA workflows (2026-12-31):** [Optional AYA-assisted workflows](AYA-ASSISTED-WORKFLOWS.md) is the binding configuration questionnaire, module reuse, help, artwork, rule authoring and manual return/import contract, with AY1–AY7 acceptance. Implemented in source with focused automated evidence; [what is outstanding](AYA-ASSISTED-WORKFLOWS.md#implementation-and-evidence-2026-12-31) includes real recipient trials and the handset pass.

**Independent engineering and security review (2027-01-01):** [assessment, findings and bounded roadmap](audits/INDEPENDENT-ENGINEERING-SECURITY-REVIEW-2027-01-01.md). Advisory; no implementation authorization.

**Latest bounded review (2027-01-01):** [after the January maintenance](audits/ENGINEERING-REVIEW-2027-01-01.md).

**Owner-approved follow-up (2026-12-31):** [Independent engineering review](audits/ENGINEERING-QUALITY-REVIEW-2026-12-31.md) findings informed the delivered bounded foundational work (#4852) and remain tracked in [issue #687](https://github.com/gamesbyian/Chunks/issues/687) and the [ordered engineering roadmap](V1-ENGINEERING-CONSOLIDATION.md#owner-approved-engineering-roadmap--2027-01-01). Further work is separately dispatched.

**Current phase (owner 2027-01-01):** [Batch 11](WORK-QUEUE.md#eleventh-hands-on-usability-batch--dispatched-2027-01-01) closeout and private signed owner APK; the [engineering roadmap](V1-ENGINEERING-CONSOLIDATION.md#owner-approved-engineering-roadmap--2027-01-01) governs subsequent bounded assignments. The earlier consolidation review is historical evidence, not an active unlimited dispatch.

**Independent engineering review (2026-12-29):** [findings, priorities and roadmap](audits/ENGINEERING-REVIEW-2026-12-29.md). Advisory input to the consolidation phase; not an assignment.

**Independent companion review (GPT-6.2, 2026-12-29):** [source-grounded findings, revalidation, coverage and roadmap](audits/INDEPENDENT-ENGINEERING-REVIEW-2026-12-29.md). Independently authored before inspecting PR #4013; advisory, no implementation authorization.

**Current shared implementation direction:** [Existing-owner convergence](ARCHITECTURE.md#converge-existing-product-owners-during-functional-completion-2026-12-22) maps the affected gate IDs to concrete existing production owners. No separate refactor campaign or scope change.

**Current outcome status:** [work queue](WORK-QUEUE.md) and [December 22 exact-variant register reconciliation](audits/V1-COMPLETION-REGISTER.md#december-22-post-semantic-reconciliation--exact-client-variants-and-dispatch-residuals). The register currently records 213.75/214 functional/decision credit (99.9%; O100 partial), plus ten assurance gates outside the score. Later Batch 10/11, LP and AY obligations and their evidence are linked from [SPEC-COVERAGE](SPEC-COVERAGE.md). Older dated status descriptions are historical; product contracts remain binding.

> **Settings architecture (2026-11-15):** [Declarative settings registry and page composition](SETTINGS-REGISTRY.md) defines stable reusable setting IDs, canonical owning stores, typed bindings and page assembly. Real per-field editors, typed settings and search/recovery paths exist. Remaining canonical descriptors/bindings, reciprocal placement and aggregate nonsecret portability are O087/O096/O098/O121/O150; see the [December 22 reconciliation](audits/V1-COMPLETION-REGISTER.md#december-22-post-semantic-reconciliation--exact-client-variants-and-dispatch-residuals).

> **Current UI naming rule (2026-11-15):** [User-facing client terminology and included source count](design/CLIENT-TERMINOLOGY-AND-INCLUDED-SCOPE.md) replaces *environment* on UI surfaces and mandates a correctly computed **N clients included** summary (not misleading *sources excluded*), preserving internal stable environment IDs.

> **Root visual geometry (2026-11-15):** [Compact root headings and control geometry](design/ROOT-HEADERS-AND-CONTROL-GEOMETRY.md) removes duplicate Transfers/Options screen titles, unifies footer selected/unselected rounded-rectangle shapes and specifies rounded-square Filters/Sort and Batch buttons. This is the binding design; remaining work and evidence belong to the queue and coverage matrix.

> **Artwork formats and Details alias (2026-11-15):** [Category-specific transfer artwork](design/TRANSFER-ARTWORK-ASPECT-RATIOS.md) supersedes video-square preference; the [unified Details design](design/TRANSFER-DETAILS-UNIFIED-IDENTITY.md) uses only short connection alias and natural media art formats. Check current source and source-bound receipts for implementation and accepted tiers.

> **Approved Transfer Details design (2026-11-15):** [Unified identity-first Details](design/TRANSFER-DETAILS-UNIFIED-IDENTITY.md) is the current presentation contract: merge torrent and media identity at top, preserve separate name/identification/artwork actions and fixed-footer navigation, eliminate duplicate headings/back/artwork panel. Implementation and physical-device acceptance remain separate.

> **Approved Connections design (2026-11-15):** [Unified saved-profile roster](design/CONNECTIONS-UNIFIED-ROSTER.md) governs connected-first, one-card-per-profile status and contextual actions, compact zero-state onboarding and per-profile Manage. Use the queue and coverage matrix to identify remaining implementation and installed acceptance.

**Owner-approved Add/client polish (2026-11-13):** [Add destination and outcome UX](design/ADD-DESTINATION-AND-OUTCOME.md) binds compact Local/named-connection Add chips, short-name-only status, one in-place operation outcome, matched transfer stripe/label/dot colours and contextual rather than permanent remote folder explanations. Reconcile remaining work through the queue and current shared Add implementation.

**Chunks full-product closure:** [Detailed technical requirements inventory](TECHNICAL-COMPLETENESS-REQUIREMENTS.md) (all adopted advanced IDs, specialist and implied journeys); [WORK-QUEUE](WORK-QUEUE.md) R5 owns execution, [#2176](https://github.com/gamesbyian/Chunks/issues/2176) tracks closure. Existing scope exclusions remain.

# Chunks active product contract index

**Active delivery policy:** [Accelerated functional development](ACCELERATED-DEVELOPMENT.md) (2026-12-15) governs development integration, agent autonomy, testing cadence, flexible dispatch and deferred qualification; all existing product contracts and the final gate remain binding.

**Approved Transfers design (2026-11-13):** [Compact list-first Transfers UI contract](design/TRANSFERS-COMPACT-LIST-FIRST.md) binds screen hierarchy, conditional All/individual count chips, search/filter/sort/batch compactness, above-list live summary, removal of bottom dashboard and placement of client colours under Connections/Options. Reconcile remaining implementation with [WORK-QUEUE](WORK-QUEUE.md); physical-device acceptance remains a separate tier.

**Remote Save to directory browsing:** [Canonical rTorrent directory browser / New folder feature contract](REMOTE-DIRECTORY-BROWSER.md) and [UI design](design/REMOTE-DIRECTORY-BROWSER.md) govern the implemented per-profile browser and capability-gated New folder path, exact account isolation and manual fallback. [Issue #1680](https://github.com/gamesbyian/Chunks/issues/1680) and [coverage](SPEC-COVERAGE.md) retain provider, physical-device and assembled-acceptance limits; list-only evidence never qualifies folder creation.

**Remote client terminology (2026-11-27):** a remote BitTorrent client is a **remote client**, a saved relationship is a **connection**, and **server** is reserved for components that accept network requests; see [clients, not servers](design/CLIENT-TERMINOLOGY-AND-INCLUDED-SCOPE.md#clients-not-servers-owner-directive-2026-11-27). **Local Device terminology:** The app's built-in torrent environment is **Local Device** in the UI, `Local` in code, and `local` as its exact environment ID. Older **Phone** wording in dated evidence is historical. Current feature specs, navigation and engine APIs use the canonical identity; see [unified environments](UNIFIED-ENVIRONMENTS.md).

**Binding design and recovery contracts:** [Eight solid-colour Options cards](design/OPTIONS-SOLID-COLOUR-INDEX.md) and [Options information architecture](OPTIONS-INFORMATION-ARCHITECTURE.md); [existing and foreign partial-data reuse](FOREIGN-PARTIAL-TORRENT-RECOVERY.md), [local collision policy](LOCAL-TORRENT-COLLISION-POLICY.md), and [existing-transfer file repair](TRANSFER-FILE-RECOVERY.md). These define required behavior; inspect live source and the technical inventory for implemented slices and remaining scope.

**Native engine capabilities:** [Native engine controls](NATIVE-ENGINE-CAPABILITIES.md) governs adopted capability behavior.

**Unified closure inventory:** [one outcome register](audits/V1-COMPLETION-REGISTER.md).

**Start work:** [AGENTS](../AGENTS.md) → the applicable [work package](WORK-QUEUE.md#dependency-first-completion-dispatch) and relevant product contracts. This is a task lookup, not a reading list.

**Branding:** [Android and full product naming contract](BRANDING-AND-APP-IDENTITY.md) covers the concise Android label, full store title, in-app wordmark and QA preview names.

**Product instructions:** [PRODUCT](PRODUCT.md) · [UX](UX.md) · [ARCHITECTURE](ARCHITECTURE.md) · [SECURITY](SECURITY.md) · [DECISIONS](DECISIONS.md). The [owner-approved unified UX/media requirements](NEXT-PUSH-UX-RECONCILIATION-2026-11-09.md) specify the single-row footer, All/device/server list parity, Add-only metadata choice and automatically applied artwork, while [OPTIONS](OPTIONS-INFORMATION-ARCHITECTURE.md), [TRANSFER-ARTWORK](TRANSFER-ARTWORK.md) and [SMART-ROUTING](SMART-ROUTING-AND-SOURCE-LIFECYCLE.md) govern the domain specifics.

## Agent entry points

Choose the relevant contract; no need to read this directory sequentially.

- [AGENTS](../AGENTS.md): required operating instructions and safety rules.
- [WORK-QUEUE](WORK-QUEUE.md): concise active priority/order authority; reconcile with live PRs/issues.
- [Real-transfer-first acceptance](REAL-TRANSFER-ACCEPTANCE.md): evidence for an affected transfer or safety boundary.

- [User-directed file operations](USER-DIRECTED-FILE-OPERATIONS.md): canonical conflict/Replace/Keep both/Skip rules and precise Android provider API distinctions; #809 implementation remains gated.

- [SPEC-COVERAGE](SPEC-COVERAGE.md): required versus implemented capability and acceptance gaps.
- [CI-POLICY](CI-POLICY.md): task-specific workflow and diagnostic reference.

## Advanced operations (normative feature contracts)

- [Intake, queue and policies](INTAKE-QUEUE-AND-POLICIES.md): 21 catalogue gap items plus **owner-approved optional integrated Discovery**, explicit master off switch, and source/auto-add consent, alongside queue, schedules and traffic rules.
- [Files, protocol and diagnostics](FILES-PROTOCOL-AND-DIAGNOSTICS.md): 27 archive/link, piece/peer/network privacy, diagnostics and partial-preview requirements.
- [Remote integrations and settings portability](REMOTE-INTEGRATIONS-AND-PREFERENCES.md): 10 gap items plus **owner-approved secondary Server tools**, service-health/quota visibility and limited capability-gated service actions; opt-in adapters and preferences.
- [Smart Seeding Rules](SMART-SEEDING-RULES.md): owner-approved policy, generated editable rule names and explicit named-environment applicability.

- [Task outcomes and continuity](TASK-OUTCOMES-AND-CONTINUITY.md): MF02 end-to-end evidence receipts and MF04 non-destructive human task resumption (binding; first MF02 slice implemented, MF04 planned).
- [Effective-policy explanations](EFFECTIVE-POLICY-EXPLANATIONS.md): MF31 rule winners, conflicts, precedence traces and safe simulations (binding; implemented, physical TalkBack unclaimed).

## Owner-approved niche workflow contracts

- [Create & Share advanced options](CREATE-AND-SHARE.md#optional-advanced-sharing-embedded-tracker-browser-peers-and-subscription-feeds): optional tracker, WebRTC/browser-peer compatibility and share subscription feeds, without changing the core wizard.
- [Cross-seeding and verified payload copy](CROSS-SEED-AND-PAYLOAD-COPY.md): compare existing bytes against new torrent metadata and copy actual payloads safely; distinct from job-only Copy/Move Transfer.
- [Media inspection](MEDIA-INSPECTION.md): on-demand container/codec/track properties and bounded local/remote preview thumbnails.
- [Event automation](EVENT-AUTOMATION.md): opt-in conditional rules, saved filters, redacted webhooks and Android handoffs without unrestricted scripts.
- [Existing-service integrations](EXISTING-SERVICE-INTEGRATIONS.md): Prowlarr-compatible torrent indexer connections and narrowly authorized remote storage sync; secondary flows.

## Normative foundations

- [Feature experience contract](FEATURE-EXPERIENCE-CONTRACT.md): interaction states, placement and functional accessibility for the affected feature.

- [Search matching](SEARCH-MATCHING.md): Android v1 typo-tolerant Options, file and transfer search; matching, identity, performance and acceptance contract.

- [PRODUCT](PRODUCT.md): feature scope and user promises.
- [UX](UX.md): navigation, interactions, states, accessibility.
- [ARCHITECTURE](ARCHITECTURE.md): domain model, engine boundaries and execution design.
- [SECURITY](SECURITY.md): threat model, auth, storage and destructive safety.
- [DECISIONS](DECISIONS.md): stable decision record and supersession.
- [EXTERNAL-FILE-ACCESS](EXTERNAL-FILE-ACCESS.md): Android Open with, remote byte-range reads, streaming bridges, file security and acceptance.
- [PLEX-FILENAME-REPAIR](PLEX-FILENAME-REPAIR.md): minimal-change Plex compatibility analysis tied to safe filename, alias and library-copy workflows.
- [TRANSFER-FILE-RECOVERY](TRANSFER-FILE-RECOVERY.md): find displaced or renamed existing data and safely restore transfer mappings.
- [SMART-SEEDING-RULES](SMART-SEEDING-RULES.md): ratio, duration and upload-rate groups, tracker matching, Add review and safe unattended assignment.
- [UNIFIED-ENVIRONMENTS](UNIFIED-ENVIRONMENTS.md): shared Local Device and remote-client experience and scoped settings.
- [CREATE-AND-SHARE](CREATE-AND-SHARE.md): anonymous and authenticated torrent creation, seeding and publishing, service profiles, privacy, and acceptance.
- [CROSS-ENGINE-TRANSFER-JOBS](CROSS-ENGINE-TRANSFER-JOBS.md): job-only Copy/Move; no payload transfer.
- [SMART-REMOTE-CONNECTION](SMART-REMOTE-CONNECTION.md): discovery, security and multi-profile onboarding.
- [TRANSFER-ARTWORK](TRANSFER-ARTWORK.md): enrichment, provider provenance and user overrides.
- [TRANSFER-PRIVACY-LOCK](TRANSFER-PRIVACY-LOCK.md): per-environment access control.
- [STORAGE-AND-EXTRACTION](STORAGE-AND-EXTRACTION.md): storage, cleanup, extraction and provenance.
- [RTORRENT-COMPATIBILITY-MATRIX](RTORRENT-COMPATIBILITY-MATRIX.md): verified RPC compatibility.
- [TRANSFER-SNAPSHOTS](TRANSFER-SNAPSHOTS.md): portable transfer definition backup and restoration.

## Implementation and operations (as relevant)

- [BUILD](BUILD.md): build and local verification.
- [SEEDHOST-REMOTE-TESTING](SEEDHOST-REMOTE-TESTING.md): approved test topology and safety.
- [PUBLIC-TORRENT-FIXTURES](PUBLIC-TORRENT-FIXTURES.md): lawful test fixtures.
- [User-supplied test inputs](USER-SUPPLIED-TORRENT-TEST-INPUTS.md): controlled owner-provided fixtures.

- [Dispatch coordination](AGENT-LANES.md): **no fixed lanes or agent identities**; coordinate actual overlapping files/interfaces only.

## Where to put new information

A user-facing promise goes in PRODUCT or its linked feature contract; screen behavior in UX; implementation details in ARCHITECTURE; a binding choice in DECISIONS; proof in owning PR/run (QUALITY-LEDGER indexes archives); required test coverage in SPEC-COVERAGE; prioritized work in WORK-QUEUE. Use concise cross-references rather than distributing whole requirements across all seven files.



<a id="chunks-documentation-index"></a>
<a id="documentation-verification"></a>
[Reference catalogue](REFERENCE-CATALOGUE-2026-12-15.md) (historical, specialist and deferred material; deliberate lookup only).
