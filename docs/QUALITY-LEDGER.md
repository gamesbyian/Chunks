# Chunks evidence and release gate ledger

**Evidence index, not a status log.** The original 1,058,524-byte ledger is preserved byte-for-byte in [QUALITY-LEDGER-HISTORY-2026-11-25.md](QUALITY-LEDGER-HISTORY-2026-11-25.md), Git blob `ea43be8dc3ac990f37f6f8ee6d97fe054b8e5b36` from [main d03a781a](https://github.com/gamesbyian/Chunks/blob/d03a781a4275d90726c0c2ac7155ff942736eb07/docs/QUALITY-LEDGER.md). Search that dated archive by PR number, run ID, source SHA, test name, client or date; raw historical failures and their qualifications remain intact. Do not reinterpret historical accepted/pending statements as current status.

Current progress is maintained in the [outcome register](audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md); use the [December 22 dispatch reconciliation](audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md#december-22-post-semantic-reconciliation--exact-client-variants-and-dispatch-residuals) to distinguish missing implementation from qualification. Do not reinterpret archived evidence as an active assignment.

## Locate evidence

| Scope | Evidence entry point |
|---|---|
| Through 2026-11-25 | [Complete historical ledger](QUALITY-LEDGER-HISTORY-2026-11-25.md) |
| CI cost, exact-source APK sharing, AVD investigation | [CI optimization evidence](audits/CI-OPTIMIZATION-2026-11-25.md), [#10](https://github.com/gamesbyian/Chunks/issues/10) |
| Engineering audits and dispositions | [#687](https://github.com/gamesbyian/Chunks/issues/687), [pass 2](audits/ENGINEERING-AUDIT-2026-11-25.md) |
| Remote mutation/uncertainty and exact observation | [#2026](https://github.com/gamesbyian/Chunks/issues/2026), [#2025](https://github.com/gamesbyian/Chunks/issues/2025) |
| Add authority / physical intake | [#1844](https://github.com/gamesbyian/Chunks/issues/1844), [#1786](https://github.com/gamesbyian/Chunks/issues/1786) |
| December 9 integrated product cohorts | [Archive/views #2639](https://github.com/gamesbyian/Chunks/pull/2639), [media/pieces #2644](https://github.com/gamesbyian/Chunks/pull/2644), [queues #2643](https://github.com/gamesbyian/Chunks/pull/2643), [Local/E1 #2640](https://github.com/gamesbyian/Chunks/pull/2640), [CI attribution #2655](https://github.com/gamesbyian/Chunks/pull/2655) |
| Local full identity, verified bytes and stopped reconstruction | [fcaa4a16676b984d50bec486dd18a611e7d0c1b4](https://github.com/gamesbyian/Chunks/pull/2763#issuecomment-7663113351) and [899d3aacfb8e702b078b17dd5b18d2ac9863b9b9](https://github.com/gamesbyian/Chunks/pull/2783#issuecomment-7664661598). See [engineering boundaries](TECHNICAL-COMPLETENESS-LEDGER.md) and [outcome trace](audits/ANDROID-CLOSURE-CONTRACT-TRACE-2026-12-09.md). |
| Local file ownership and nested Downloads | [7a75e01846f7110cba5432863c8ef818e189e9e1](https://github.com/gamesbyian/Chunks/pull/2795#issuecomment-7665535270), merged [09d8b878](https://github.com/gamesbyian/Chunks/commit/09d8b8782c2533cd1ff7677ee99b04ca1fb89477). See [recovery boundaries](TRANSFER-FILE-RECOVERY.md). |
| BEP 52 recovery, handoffs and stopped ranges | [3d0f4c76721012e78cc98af58c9405088d050ab2](https://github.com/gamesbyian/Chunks/pull/2807#issuecomment-7667791241), merged [ea91bc59](https://github.com/gamesbyian/Chunks/commit/ea91bc59d27b865a41c8a699a3325d8f1593bf4b). See the [technical ledger](TECHNICAL-COMPLETENESS-LEDGER.md). |
| Full peer identity, stopped deletion and full donor proof | [dafc3c626085135e7fe6967279506840ddb85537](https://github.com/gamesbyian/Chunks/pull/2826#issuecomment-7668863131), merged [27f61453](https://github.com/gamesbyian/Chunks/commit/27f61453b7fd51e56840e1cb5cfdbdd44fd7ff47). See the [technical ledger](TECHNICAL-COMPLETENESS-LEDGER.md). |
| Hybrid preflight, exact file search and aligned stopped v1 donor | [f2c650cab31f44f05e205a5911fdf0a6467705e9](https://github.com/gamesbyian/Chunks/pull/2833#issuecomment-7669174301), merged [8f0b99e9](https://github.com/gamesbyian/Chunks/commit/8f0b99e9c337cbf2a90a08e0f99ef885aa7e6613). See the [technical ledger](TECHNICAL-COMPLETENESS-LEDGER.md). |
| Stopped file review and declared-name return | [15e68272255f37447490c3a910721924d0fd2c1e](https://github.com/gamesbyian/Chunks/pull/2838#issuecomment-7669634263), merged [d819d7e7](https://github.com/gamesbyian/Chunks/commit/d819d7e722f3f2e97c4f8e91e4b9300081f08bad). See the [technical ledger](TECHNICAL-COMPLETENESS-LEDGER.md). |
| December 14 product integration milestone | [#2839 exact acceptance](https://github.com/gamesbyian/Chunks/pull/2839#issuecomment-7691213421), [#2844 exact acceptance](https://github.com/gamesbyian/Chunks/pull/2844#issuecomment-7693332852), [#2849 exact acceptance](https://github.com/gamesbyian/Chunks/pull/2849#issuecomment-7717523226). Full counts, prior reds, exact artifact pairing and scope in owning PRs. |
| New evidence after this archive | [Merged PRs](https://github.com/gamesbyian/Chunks/pulls?q=is%3Apr+is%3Amerged), [Actions](https://github.com/gamesbyian/Chunks/actions), owning issue linked from [WORK-QUEUE](WORK-QUEUE.md) |

## Evidence rules

Put tested SHA/tree, job and run links, actual test counts/digests, positive/negative witnesses, failures and retry scope, and missing tiers in the owning PR/issue. Do not append a receipt here for every merge. A dated standalone archive is appropriate for unique longitudinal measurements or evidence not durably held elsewhere; index it at a meaningful milestone, never copy a session transcript. Preserve expired-artifact limitations and never equate a historical green with current qualification. [Coverage matrix](SPEC-COVERAGE.md) defines gates; [release acceptance](RELEASE-ACCEPTANCE.md) defines assembled go/no-go; [queue](WORK-QUEUE.md) alone ranks next actions.

## Stable historical links

These legacy anchors locate the original archived receipt; keep them when existing links still use the old index path.

<a id="2026-10-30-g0-red-persisted-checked-add-restore-loses-foreign-file-protection"></a>
- [2026-10-30 G0 RED: persisted checked-Add restore loses foreign-file protection](QUALITY-LEDGER-HISTORY-2026-11-25.md#2026-10-30-g0-red-persisted-checked-add-restore-loses-foreign-file-protection)

<a id="2026-11-01-0d-final-head-navigation-regressions-and-compose-teardown-receipt"></a>
- [2026-11-01 0D final head navigation regressions and Compose teardown receipt](QUALITY-LEDGER-HISTORY-2026-11-25.md#2026-11-01-0d-final-head-navigation-regressions-and-compose-teardown-receipt)

<a id="2026-10-30-integration-exact-head-acceptance-checkpoint-three-bounded-merges-g0-still-red"></a>
- [2026-10-30 integration exact-head acceptance checkpoint (three bounded merges; G0 still RED)](QUALITY-LEDGER-HISTORY-2026-11-25.md#2026-10-30-integration-exact-head-acceptance-checkpoint-three-bounded-merges-g0-still-red)

<a id="2026-10-30-bounded-g0g1-integration-four-reviewed-merges"></a>
- [2026-10-30 bounded G0/G1 integration: four reviewed merges](QUALITY-LEDGER-HISTORY-2026-11-25.md#2026-10-30-bounded-g0g1-integration-four-reviewed-merges)

<a id="2026-10-30-lead-integration-checkpoint-exact-source-evidence"></a>
- [2026-10-30 lead integration checkpoint: exact-source evidence](QUALITY-LEDGER-HISTORY-2026-11-25.md#2026-10-30-lead-integration-checkpoint-exact-source-evidence)

<a id="2026-10-30-continued-g0g1-integration-and-native-draft-handoff"></a>
- [2026-10-30 continued G0/G1 integration and native draft handoff](QUALITY-LEDGER-HISTORY-2026-11-25.md#2026-10-30-continued-g0g1-integration-and-native-draft-handoff)

<a id="transfer-observation-evidence-boundaries-jvm-tier"></a>
- [Transfer observation evidence boundaries (JVM tier)](QUALITY-LEDGER-HISTORY-2026-11-25.md#transfer-observation-evidence-boundaries-jvm-tier)

<a id="integrated-https-add-and-one-time-phone-destinations-1301"></a>
- [Integrated HTTPS Add and one-time phone destinations (#1301)](QUALITY-LEDGER-HISTORY-2026-11-25.md#integrated-https-add-and-one-time-phone-destinations-1301)

<a id="2026-10-28-android-10-downloads-restart-persistence-and-seedhost-add-ui-journey"></a>
- [2026-10-28 Android 10 Downloads, restart persistence and Seedhost Add UI journey](QUALITY-LEDGER-HISTORY-2026-11-25.md#2026-10-28-android-10-downloads-restart-persistence-and-seedhost-add-ui-journey)
