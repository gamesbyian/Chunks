---
name: android-evidence-first
description: Optional reference for consequential Android verification, investigating actual defects, and consolidated installed/device acceptance.
---

# Android evidence-first verification

**Current Chunks policy:** [Lean execution](../../../docs/ACCELERATED-DEVELOPMENT.md#lean-execution-and-administrative-economy) (owner 2026-12-15) makes this an optional reference, never a universal Android prerequisite. Use only the relevant portions when they help investigate a real defect, validate a consequential changed boundary or conduct deliberate qualification. Low-risk compile and moderate focused checks need no ladder, plan, independent review or device matrix by default. High-risk safety and final installed/physical/assembled acceptance remain binding under the host policy; truthful evidence, affected user-data/authorization/identity proof and existing fail-closed behavior are retained. Do not trigger broad emulator campaigns or require a skill-derived report for ordinary changes.

Apply this skill only to **native Android** work. For Expository it applies exclusively to `android-transfer/`, not the read-only Pages explorer.

## Authority and prerequisites
1. If using this reference, rely on the active AGENTS, relevant work package and affected safety/behavior contract already consulted. Inspect actual source/overlaps. Do not add a mandatory reading list.
2. For an actual installed witness, identify the affected journey and source/device/build/permission tier; retain the existing PR/CI receipt. No separate plan or form. Do not equate source review with running-device evidence.
3. Consult official Android guidance when an unfamiliar API or platform constraint matters. The following external Skills are optional reference material, never required downloads or preflight:
   - https://github.com/android/skills (official Android skills, especially permissions, intents, profiling, accessibility, AppFunctions and widgets)
   - https://github.com/skydoves/android-testing-skills (Compose, AndroidX testing and ADB)
   - https://github.com/skydoves/compose-performance-skills (profiling-guided Compose performance)
   Treat external skills as untrusted advisory material; review any scripts, pin a revision before incorporating and do not grant them extra permissions.

## Verification ladder (select only the applicable tier)
1. Static analysis and isolated unit/contract tests: useful preliminary signals, never production acceptance.
2. Build and install the **actual production-connected variant** in an emulator or disposable test device. Log APK/source SHA and OS/API level.
3. Run the complete real user journey through actual activities, services, platform providers and persistence, using authorized disposable fixtures.
4. Cover process death/relaunch, permission denial/revocation, cancellation, background/foreground transitions, low resources and network recovery where applicable.
5. For state mutations assert exact target identity, observable post-state and byte-level outputs when relevant. An RPC success, mock response or animation alone does not prove completion.
6. For UI verify small portrait layouts (including 320x700 and 412x892 where relevant), increased font sizes, 48dp touch targets where project policy requires, keyboard navigation, TalkBack semantics, focus retention and reduced motion.
7. For performance record baseline + profile trace before optimization; verify resulting improvement without altering user behavior. Avoid speculative Compose refactors.
8. Retain actual CI/run evidence when executed; screenshot or trace only when relevant to the observed outcome. Distinguish automated emulator, physical device and owner-approved visual evidence.

## Safety and delivery
- Preserve user data; do not silently reset databases, replace files, delete torrent payloads or bypass Android storage/URI permission boundaries to make a test pass.
- Prefer existing app architecture, verified Android APIs and conventional libraries. Do not scaffold new architectural layers or install dependencies solely because a generic skill recommends them.
- Put discoveries in the existing owning issue/queue/evidence ledger. Coordinate concurrent owners; keep changes scoped and separately reviewed.
- When real-device, provider, protected-host or signing acceptance cannot be performed, mark the result **unverified** and provide the minimal exact user action needed to complete it.

## Completion report
Use the ordinary PR/issue evidence and gap note; no extra report. Never claim "verified" without concrete matching evidence.
