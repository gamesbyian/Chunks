# Chunks agent operating instructions

**Goal:** Complete the approved Android app as quickly as practical, with final commercial-grade quality intact. [Accelerated development](docs/ACCELERATED-DEVELOPMENT.md) governs this phase. Implement production functionality, verify in proportion to risk and integrate your own work. Final review and comprehensive qualification follow functional completion.

## Start and authority

Use the owner's assignment, [work queue](docs/WORK-QUEUE.md#dependency-first-completion-dispatch) and relevant [product contracts](docs/INDEX.md). Read the [December 22 exact-variant reconciliation](docs/audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md#december-22-post-semantic-reconciliation--exact-client-variants-and-dispatch-residuals) for assigned gate IDs and residuals before starting; the earlier record-only triage is superseded. F/V/E/D/Q are dispatch classes, not closure counts. Recover #3652, #3661 and #3842 if relevant; do not repeat merged work or a blanket audit. Inspect relevant code/live overlaps and reuse existing work or compatible external code where useful. Consult the [handoff](docs/NEXT-PUSH-HANDOFF-2026-11-08.md) when needed. Solve the task directly; prefer the simplest complete production solution. Avoid unrequested refactors, abstractions, tests and documentation that do not materially enable the assigned outcome. Seek additional references only for a concrete unanswered question.

Choose your own implementation, architecture, decomposition, tools, sequencing and checks. Existing owner authority persists throughout the assignment. Make reversible engineering decisions independently; ask only about material product/scope choices or actions outside authorization. No fixed roles, compulsory delegation, scripted reasoning, artificial resource/effort quotas or review rituals. Keep working on useful independent tasks until the assignment is complete, actual resources are exhausted or a real blocker prevents progress. Use repo/hosted CI, not owner PC/Desktop Commander.

For functional-progress updates, use the [canonical scoring projection](docs/audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md#functional-completion-measurement-active-baseline-2026-12-22) and `python3 tools/v1_functional_progress.py`. After integrating changed behavior or discovering material new source evidence, revise only affected score rows with the exact PR/commit and rationale. Do not award progress for branch-only work or tests alone, change scoring scope unilaterally, or hold safe merges on score bookkeeping. No extra CI or blanket audit.

## Non-negotiable behavior

All adopted requirements remain binding; [specific product and permission boundaries](docs/ACCELERATED-DEVELOPMENT.md#product-and-permission-boundaries) consolidate the detailed operating rules. In particular:

- One source-first Universal Add, exact client/account/full torrent identity, source, Place, Start, file choices and original-file consent; one app-owned authority. One Transfers/Details browser and four-root footer. Mode switches don't mutate jobs. Keep alias/name/path/published copy distinct; [job and identity contracts](docs/CROSS-ENGINE-TRANSFER-JOBS.md).
- Requested/acknowledged/verified/refused/uncertain differ. Fresh exact readback, no blind retry; timeout/cancellation cannot prove absence of a write. Copy/Move jobs only; separately consented source-job retirement, preserving files.
- Scoped destructive consent and independent proof; no path escape, unrelated cleanup or shared-payload deletion. Exclusive non-replacing writes; reviewed Replace only as allowed by [file](docs/USER-DIRECTED-FILE-OPERATIONS.md) and [collision](docs/LOCAL-TORRENT-COLLISION-POLICY.md) contracts. Unsafe paths stay disabled.
- Verify transport/tenant/profile; protect credentials, private URI/passkeys and metadata consent. No HTTPS downgrade or instance substitution. Preserve defaults, accessibility, truthful pending/offline states and no Compose-time I/O. [Security](docs/SECURITY.md), [experience](docs/FEATURE-EXPERIENCE-CONTRACT.md), [licensing](docs/LICENSING-AND-ATTRIBUTION.md).
- [Seedhost](docs/SEEDHOST-REMOTE-TESTING.md) scoped exact existing-job authorization only; preserve bystanders, delete only exact authorized fixtures with file-level proof. Trusted-main manual arming, no protected writes on PR/push, no secret exposure or automatic private-tracker operations. Public licensed fixtures for untrusted CI.

## Evidence and delivery

[Development risk gates](docs/ACCELERATED-DEVELOPMENT.md#development-integration-and-checks): compile and proportionate checks; consequential data/security/identity changes require affected real positive/negative proof and independent review. No skipped/red/stale/ACK as evidence; [real transfer proof](docs/REAL-TRANSFER-ACCEPTANCE.md) outranks mocks. Preserve D8 actual defect/new oversized-method guards and affected runtime proof. Preserve state/key/lifecycle ownership in new or materially changed Compose UI: favor small named composables with ordinary returns rather than labelled early returns inside inline `key` blocks or wrapping large composable bodies in captured lambdas. No refactoring of working UI merely for this guidance. Do not offer or publish an APK without applicable [Build](docs/BUILD.md) acceptance; no owner installation for diagnosis.

<a id="optional-references-and-closeout"></a>
## Closeout

Ship safe usable slices promptly, prioritizing missing/dependency-unblocking behavior over easy patch counts. Coordinate actual overlap and avoid duplicate builds; do not repeat unsuccessful checks without a changed input, diagnosis or plausible transient cause. Resolve in-scope defects, not every discretionary review suggestion. Record actual implementation, evidence and remaining blockers in existing PR/issue; update the [closure register](docs/audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md) for changed outcomes. No prescribed diaries, duplicate status or document quotas.
