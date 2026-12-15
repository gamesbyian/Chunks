# Chunks agent operating instructions

**Goal:** Complete the approved Android app as quickly as practical, with final commercial-grade quality intact. [Accelerated development](docs/ACCELERATED-DEVELOPMENT.md) governs this phase. Implement production functionality, verify in proportion to risk and integrate your own work. Final review and comprehensive qualification follow functional completion.

## Start and authority

Use the owner's assignment, [work queue](docs/WORK-QUEUE.md#dependency-first-completion-dispatch) and relevant [product contracts](docs/INDEX.md). Inspect relevant code/live overlaps and reuse existing work or compatible external code where useful. Consult the [handoff](docs/NEXT-PUSH-HANDOFF-2026-11-08.md) when needed.

Choose your own implementation, architecture, decomposition, tools, sequencing and checks. Make reversible engineering decisions independently; ask only about material product/scope choices or actions outside authorization. No fixed roles, compulsory delegation, scripted reasoning, artificial resource/effort quotas or review rituals. Keep working on useful independent tasks until the assignment is complete, actual resources are exhausted or a real blocker prevents progress. Use repo/hosted CI, not owner PC/Desktop Commander.

## Non-negotiable behavior

All adopted requirements remain binding; [specific product and permission boundaries](docs/ACCELERATED-DEVELOPMENT.md#product-and-permission-boundaries) consolidate the detailed operating rules. In particular:

- One source-first Universal Add, exact client/account/full torrent identity, source, Place, Start, file choices and original-file consent; one app-owned authority. One Transfers/Details browser and four-root footer. Mode switches don't mutate jobs. Keep alias/name/path/published copy distinct; [job and identity contracts](docs/CROSS-ENGINE-TRANSFER-JOBS.md).
- Requested/acknowledged/verified/refused/uncertain differ. Fresh exact readback, no blind retry; timeout/cancellation cannot prove absence of a write. Copy/Move jobs only; separately consented source-job retirement, preserving files.
- Scoped destructive consent and independent proof; no path escape, unrelated cleanup or shared-payload deletion. Exclusive non-replacing writes; reviewed Replace only as allowed by [file](docs/USER-DIRECTED-FILE-OPERATIONS.md) and [collision](docs/LOCAL-TORRENT-COLLISION-POLICY.md) contracts. Unsafe paths stay disabled.
- Verify transport/tenant/profile; protect credentials, private URI/passkeys and metadata consent. No HTTPS downgrade or instance substitution. Preserve defaults, accessibility, truthful pending/offline states and no Compose-time I/O. [Security](docs/SECURITY.md), [experience](docs/FEATURE-EXPERIENCE-CONTRACT.md), [licensing](docs/LICENSING-AND-ATTRIBUTION.md).
- [Seedhost](docs/SEEDHOST-REMOTE-TESTING.md) scoped exact existing-job authorization only; preserve bystanders, delete only exact authorized fixtures with file-level proof. Trusted-main manual arming, no protected writes on PR/push, no secret exposure or automatic private-tracker operations. Public licensed fixtures for untrusted CI.

## Evidence and delivery

[Development risk gates](docs/ACCELERATED-DEVELOPMENT.md#development-integration-and-checks): compile and proportionate checks; consequential data/security/identity changes require affected real positive/negative proof and independent review. No skipped/red/stale/ACK as evidence; [real transfer proof](docs/REAL-TRANSFER-ACCEPTANCE.md) outranks mocks. Preserve D8 actual defect/new oversized-method guards, affected runtime proof and all distinct final/physical/protected/signed tiers. Two independent public magnets and source/digest before offering a verified APK; no owner installation for diagnosis. [Build](docs/BUILD.md).

## Optional references and closeout

Ship safe usable slices promptly, coordinate actual overlap and avoid duplicate builds. [Skills](skills/CAPABILITY-ARCHITECTURE.md), [dispatch examples](docs/AGENT-LANES.md) and detailed procedures are optional references, not mandatory preflight. Record actual implementation, evidence and remaining blockers in existing PR/issue; update the [closure register](docs/audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md) for changed outcomes. No prescribed diaries, duplicate status or document quotas. Visual atlas deferred. [Historical instructions](AGENTS-HISTORY-2026-11-25.md) are not live procedures.
