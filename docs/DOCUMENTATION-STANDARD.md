# Documentation architecture and agent authoring standard

Routine onboarding and active queues contain only current implementation priorities, binding safety boundaries and directly useful task references. Place historical campaign instructions, deferred obligations, specialist methods and final qualification in clearly scoped reference records; do not advertise them as optional preflight. Preserve product contracts, exact evidence and legacy citations. Retrieve archived material only when a concrete task needs it; no recurring archive-maintenance obligation.

**Active owner direction (2026-12-15):** [Accelerated functional development](ACCELERATED-DEVELOPMENT.md) governs intermediate integration, evidence timing, dispatch and testing. The full product requirements and final qualification below remain binding for the finished app; execute their comprehensive evidence at consolidated checkpoints/hardening rather than automatically per ordinary PR. Retain affected safety tests and truthful evidence.

**Binding authoring policy: active documents are instructions, not status diaries.** Current closure status belongs to the canonical 224-ID outcome register; the queue sets priorities, contracts set requirements, issues preserve scoped residuals/evidence. A dated reconciliation is a dispatch snapshot, never a new denominator or a competing acceptance standard. When status changes, update the affected register row and owner issue/PR; fix any misleading live instruction that would cause duplicate work. Do not propagate new numerical estimates across reference files. The [functional scoring projection](audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md#functional-completion-measurement-active-baseline-2026-12-22) is the sole numerical functional-progress method, derived from the 224-ID register (qualification-only rows remain binding but excluded from the score). Update affected rows with exact integrated/source evidence, not a separate status ledger or extra routine audit. [Lean execution](ACCELERATED-DEVELOPMENT.md#lean-execution-and-administrative-economy) governs ordinary development; no mandatory documentation sweep, byte/line cap, count of status files, execution card or parallel docs PR.

Material ownership changes belong in the [existing PR description/closeout](../AGENTS.md#closeout), not a new ADR, worksheet, status file or duplicate queue; only update the existing contract or issue if its actual facts or residuals change.

**Environment names:** Use **Local Device** for the on-device UI environment, `Local` for its implementation and `local` for its persisted identity. Phone/tablet/handset may describe physical form factors, never a separate engine or scope. Clean-install development APKs do not require migration from pre-refactor app preferences. Update current code examples and requirements, leaving historical evidence in dated archives.

- **AGENTS, AGENT-LANES, WORK-QUEUE, current development handoff and implementation plans** state desired outcomes, actual scope/authority, dependencies, binding constraints and meaningful completion criteria. Leave implementation order, files/interfaces, agent decomposition and method to the agent's judgment unless a specific dependency or safety boundary requires them. Remove redundant process rules; do not use generic effort boosters or prescribe a report for every work item.
- **PRODUCT, UX, ARCHITECTURE, OPTIONS and feature specifications** must describe desired behaviour, states, defaults, APIs/interfaces, exclusions and edge-case tests. Do not prepend rolling PR histories, retrospective commentary, old SHAs or claims of what an agent did last.
- **SPEC-COVERAGE** must be a compact requirement-to-test matrix and clearly label unverified gates. For user-visible work, keep functional and experience acceptance distinct; use [FEATURE-EXPERIENCE-CONTRACT](FEATURE-EXPERIENCE-CONTRACT.md) as delivery procedure rather than creating a second visual backlog. **QUALITY-LEDGER** is a compact evidence index. Owning PRs/issues and linked Actions runs hold the exact-source receipts (including failures, SHA/tree, APK hashes, test counts, tiers and limitations); dated archives preserve unique long-form evidence.
- **Dated historical plans and handoffs** belong in immutable Git revisions or indexed archives. Living documents use stable descriptive filenames; do not append historical dispatches to active instructions. Link them from INDEX. Preserve original failures and audit provenance; do not delete test-history facts to make the queue look green.
- **Dispatch ownership is temporary and task-scoped.** Chunks has no fixed agent count, numbered roles or permanent lanes. Active queue/handoffs may name technical work areas, dependencies, live PR conflicts and conditional review steps, but may not reserve files, implementation, integration or documentation for a numbered agent. The owner's current dispatch determines scope, including cross-domain work. Coordinate actual simultaneous edits without inventing agent leases; keep historical numbered allocations in archive only.
- **On integration:** record the receipt in the owning PR/issue and update materially affected current records at coherent milestones. No redundant parallel status updates, but updates to several affected status files in one feature PR are allowed and encouraged when that is more efficient than a separate PR. No fixed document size or count gate. Keep actual evidence and archive identity.
- **Review gate:** refuse a docs change that adds a progress-log paragraph to an active spec/queue/agent contract, creates a second backlog, claims tested status without source evidence, or removes a currently required invariant.

Use [agent instructions](../AGENTS.md) and the relevant [queue package](WORK-QUEUE.md#dependency-first-completion-dispatch); consult [coverage](SPEC-COVERAGE.md), [evidence ledger](QUALITY-LEDGER.md) or [archive links](INDEX.md) only when needed for the affected claim or task.

## Start here: authority by question

| Question | Canonical source | What does not override it |
|---|---|---|
| What should Chunks do? | [PRODUCT](PRODUCT.md) and narrowly scoped contracts linked from it | A PR description, queue note, screenshot or implementation shortcut |
| What does the user see/do? | [UX](UX.md) plus linked feature UX contracts | A mockup or unit-test fixture |
| How is it built safely? | [ARCHITECTURE](ARCHITECTURE.md), [SECURITY](SECURITY.md), feature technical contracts | Unreviewed code assumptions |
| Why was a choice made? | [DECISIONS](DECISIONS.md) (decision identifier + status) | Chronological chat transcripts |
| What is implemented and proven? | [QUALITY-LEDGER](QUALITY-LEDGER.md) and [SPEC-COVERAGE](SPEC-COVERAGE.md), checked against live code and CI | An aspirational requirement or prior milestone claim |
| What should an agent work on now? | [WORK-QUEUE](WORK-QUEUE.md), reconciled with live issues/PRs | Historic TODOs or document ordering |
| How must an agent operate? | [AGENTS](../AGENTS.md), [CI-POLICY](CI-POLICY.md) and specialized agent contracts | Informal handoff instructions |
| Where are documents? | [Documentation index](INDEX.md) | A guessed filename or broad repository search |

**Conflict precedence:** explicit latest owner correction and safety constraints → canonical narrowly scoped feature contract → governing PRODUCT/UX/ARCHITECTURE/SECURITY contract → DECISIONS entry → implementation plans. If two normative documents disagree, do not pick whichever is newest by timestamp; reconcile the discrepancy explicitly, preserve history in the decision ledger and flag unresolved product ambiguity. Code and tests describe observed behavior, not permission to override the product contract.

## Document types and their boundaries

1. **Product contract:** durable user-observable promises, defaults, invariants and exclusions. No PR-by-PR progress logs.
2. **Feature contract:** bounded behavior, non-goals, exact identities/scopes, user journey, failure semantics, capability differences and acceptance criteria. The canonical feature owner is linked from PRODUCT/UX; cross-references summarize rather than restate.
3. **UX guide:** information architecture, state transitions, copy/labels, accessibility, screen sizes and empty/loading/offline/error flows. Separate design aspiration from physically accepted UI.
4. **Architecture/security:** data models, commands, trust boundaries, authorization, recovery, portability and test seams. Distinguish capability existence, permission and verification.
5. **Decision ledger:** stable ID, classification (owner/binding, provisional, open, superseded), rationale, alternatives, implications and link to authoritative contract. Append a new decision for a material reversal rather than silently rewriting history.
6. **Coverage/evidence:** requirement ID, planned/partial/implemented status, tested SHA and test tier, gaps and linked issue. “Implemented” must identify the precise slice, not imply whole-feature completion.
7. **Work queue:** one dependency-first executable list with prerequisite, owner/lane, validation gate, blocker, issue/PR and order. P0 reliability/identity/QA gates outrank discretionary feature expansion; chronological date or feature inventory sequence never sets priority. Preserve substantial time-sensitive snapshots in dated archives and point to them; do not place chronological milestones or PR-by-PR narratives in the active queue.
8. **Reference/operations/handoff:** factual usage instructions and exact reproduction commands; do not introduce new product requirements incidentally.

## Required feature-contract template

For a genuinely new or substantially redefined product contract, use applicable headings below. Existing specified features do not need a new contract or template; avoid empty headings and redundant prose:

- **Purpose and authority:** link to governing product rule and decision ID
- **Scope / exclusions:** included and excluded behaviors, local and remote support
- **Terminology and identities:** stable keys; transfer job versus payload/file, profile and Place
- **User journey and UI states:** entry, normal path, cancellation, offline/error/uncertain, exit
- **Settings and defaults:** global/environment/transfer scope, persistence and migration
- **Capabilities and security:** permissions, feature detection, privacy, prohibited fallback
- **Failure, recovery and invariants:** idempotence, readback, stale state and destructive boundaries
- **Acceptance matrix:** deterministic testable assertions, environment variants and evidence tier
- **Implementation/evidence status:** separated from requirements; link to coverage/quality ledger
- **Related artifacts:** precise links to architecture, UX, tests, queue, issues and PRs

<a id="keep-execution-cards-short-and-source-grounded"></a>
## Delivery records

Ordinary delivery needs only the existing PR/issue receipt. Do not build another parallel plan document for each hypothesis. Scope release-blocking classifications to the actual reachable unsafe capability; an optional operation that is safely disabled is not automatically a whole-app G0 blocker, although it remains unfinished. After two non-progressing implementation revisions, explicitly revisit assumptions and upstream behavior before adding a new branch or subsystem. CI reds must distinguish unexecuted harness/boot tests from product assertion failures; neither is a success.

## Agent change protocol

1. Inspect live main, active PRs, relevant specs and current work queue before proposing edits. Follow AGENTS and preserve the font-lab exception.
2. Find a feature's **single canonical contract**. Modify that contract first; update high-level cross-references only where necessary. Do not paste a new owner directive atop every document or append duplicative mini-specs to every file.
3. Revise contradictory normative statements in place. If retaining an old decision matters, mark it superseded with the new decision ID; keep outdated execution notes in a dated history section or archive. Never leave two apparently current instructions.
4. In any new requirement, distinguish **MUST** (binding), **SHOULD** (preferred with documented exception), **MAY** (optional), and **PLANNED / PARTIAL / VERIFIED** (implementation status). Avoid words like “done,” “works,” or “safe” without bounded observed evidence.
5. Distinguish technical prerequisites, release acceptance and optional enhancement; a feature can be partially shipped yet non-gating for the next beta. Never reclassify a product promise as cancelled merely because it moved out of active development. Keep prose concise, hierarchical and skimmable. Use descriptive headings; avoid repeated dated forewords, stream-of-consciousness increments, unexplained acronyms, loose “etc.” lists and pseudo-precise percentages.
6. Use repository-relative links, stable section anchors/IDs and clear examples. Link the authoritative rule instead of copying paragraphs. Avoid external tracking/query parameters in GitHub links.
7. For actual verification claims, record code/source and evidence tier in the owning PR/issue; distinguish JVM, emulator, disposable server, development seedbox, physical Android and human visual acceptance. Refer to existing receipts rather than replicating them.
8. End with an exact scope statement, changed canonical links, open acceptance gaps and next actionable task. Documentation-only work must not claim tested Android functionality.
9. Keep documentation-only work to one contained PR; avoid automatic font CI, duplicate branches and broad formatting-only rewrites. Verify changed links and check diffs for accidental removal of requirements before merge.

## Safe cleanup / migration strategy

The existing documents contain valuable but historically accumulated text. Refactor incrementally by domain, without silently discarding owner decisions or safety preconditions. First establish authority/navigation and tag current versus historical sections. Then migrate repeated paragraphs into the canonical feature contract and replace duplicates with short links; only then reorganize deep sections. For a substantial requested migration, identify intentionally changed or moved requirements and preserve unique history; no mandatory separate checklist for routine docs edits. Treat stylistic cleanup as zero functional change until verified otherwise.

## Automated local validation

For a material documentation change, use the existing local validation or hosted documentation job; local and hosted duplicate execution is unnecessary:
```sh
python3 tools/check_docs.py
python3 -m unittest discover -s tests -p 'test_docs_check.py'
```
The checker validates repository-local Markdown targets without network access and reports unresolved heading fragments. Use `--strict-anchors` when cleaning existing anchor debt; do not weaken the link-target check to hide broken paths. Link checks are quick/local and should not spawn Android or font GitHub workflows. The checker enforces actual local link targets, required entry-point existence and archive identity. No byte limit, status-file count or Git diff classification; the old --base flag is ignored for compatibility. Historical archives are immutable evidence, not active instructions.

## UX-specific coherence gate

When a change affects user-visible behavior, first apply the shared [UX philosophy, interaction grammar and scope model](UX.md) to the full journey: entry → meaningful safe default → optional choices → requested/observed result → follow-up actions → failure/restart → later correction. A new setting belongs to one canonical effective-value evaluator and scope, even if several screens link to it. A new feature must not introduce a competing navigation destination or new meaning for Transfer, Place, Collection, environment, job-only Copy/Move or payload copy without an explicit owner decision and amendment to the owning contract.

For genuinely new or redesigned interactions, consider a casual user's teach-back and an advanced user's route to precise controls. Routine functional UI work follows existing components and product/accessibility contracts; defer comprehensive experience proof to consolidated review. For each optional Add/configuration choice, record the skipped-choice outcome and later Change route. For each status, distinguish observations, hypotheses, unknowns and safe next action. For each action, define scope, consent, uncertain outcomes and non-clobber/destructive gates. Preserve an anchor or give an explicit migration mapping when relocating previously linked material. Evidence belongs in the owning PR/issue; the evidence index locates archives and SPEC-COVERAGE defines gates. Do not append evidence as new normative UX sections.

**Migration discipline:** preserve material source headings/unique evidence and reconcile actual overlapping changes; check affected links and substantive requirements. Historical links and Git receipts suffice; no routine archive or migration campaign. A navigation improvement does not confer application readiness.

## Quality gate

A material new or changed contract should let an agent answer: **What is required? Why? Where is it implemented? What evidence supports it? What remains? Which file may I edit? How will I verify success?** If these require searching multiple contradictory paragraphs, the document is not finished.
