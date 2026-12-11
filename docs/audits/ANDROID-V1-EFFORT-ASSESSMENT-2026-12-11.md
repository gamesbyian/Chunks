# Android v1 remaining-effort assessment (2026-12-11)

**Measurement only, not a second backlog or a gate change.** The [single outcome register](ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md), [WORK-QUEUE](../WORK-QUEUE.md) and [#2176](https://github.com/gamesbyian/Chunks/issues/2176) retain authority.

Source: [main 07acaa5d](https://github.com/gamesbyian/Chunks/commit/07acaa5d662bb12f9078533adaf9afc1cd1234e1), tree `6ee6300757b0af30059a9dab13f2790a76ffe496`, register blob `20db5043260fb59b7fb139bc017d82a5a8d8f138`; [pinned register](https://github.com/gamesbyian/Chunks/blob/07acaa5d662bb12f9078533adaf9afc1cd1234e1/docs/audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md). All 224 titles and remaining-work criteria were reviewed against the source audit and its merged updates through #2712. This is a second-pass estimate from the existing production-source/evidence audit, not a fresh independent inspection of every caller or test execution. Later merged evidence supersedes older absence claims. No credit for unmerged #2713, #2683 or #2675. Original statuses unchanged: I 16, Q 32, P 153, M 13, B 7, U 3; 48 bounded integrated outcomes, 16 independently inspected named installed outcomes; full assembled release acceptance unestablished. These are counts, not effort percentages.

## Model

Class each outcome by the concrete residual work in its pinned row. Separate scope weight from implementation class: 1 bounded control or isolated slice, 2 moderate feature or several pathways, 4 broad subsystem/multiple client or consumer pathways/cross-cutting invariant. These are explicitly subjective relative scope units, not measured hours. V means primarily inspection/proof is known to remain; it does not establish that no further code is necessary. F is assurance, packaging and final delivery; C is conditional feasibility. F/C remain in the 224-row gate but are not scored as unconditional implementation. In particular candidate clients are required only as the normative feasibility contract provides; supported scope remains unknown. E represents the blocked RAR packaging and provider publication slices, which retain narrower working capabilities.

| Class | Meaning | Assumed implementation band | Rows |
| --- | --- | ---: | ---: |
| I | Integrated bounded outcome with named installed evidence | 90%–100% | 16 |
| Q | Shipping bounded path; further proof | 80%–100% | 32 |
| V | Existing main path; inspection/proof dominates known remainder | 70%–95% | 36 |
| B | Existing main path; bounded extension or correction | 55%–85% | 69 |
| S | Substantial feature slice remains | 25%–65% | 30 |
| A | Architecture or subsystem integration remains | 10%–45% | 12 |
| M | Complete production path missing | 0%–15% | 13 |
| E | Blocked product slice; narrower functionality exists | 20%–60% | 2 |
| F | Assurance, packaging or final delivery | Not scored | 8 |
| C | Conditional capability or external feasibility | Not scored | 6 |

Implementation index = sum(weight × fraction) / sum(weight) over scored outcomes. Report equal weighting alongside scope weighting as a sensitivity check. Midpoints are arithmetic midpoints, and low/high are scenarios, not statistical confidence intervals. Residual implementation units = weight × (1 − fraction), not agent-days. Avoid double-counting base shared-owner work: O173 full identity/command migration, O174 durable consumer migration, O175 file consumer integration, O177 remote wire integration; O178 stopped swarm merge, O179 active writer/cache handoff, O180 policy, O181 remote feasibility; O094 external copy vs O116 sync reconciliation; O156 bridge vs O157 actual byte copy. O193 is assembled verification rather than another client implementation. Residual overlap and scope weights are uncertain; the model cannot infer elapsed engineering effort or a schedule.

Keep qualification independent: I/Q evidence counts are actual audit classifications, not a verification completion percentage. For rough planning, verification workload per scope weight is I 0.25–0.5, Q/V 0.5–1, B/S/A/M/E 0.75–1.25, F 1–2; C unpriced pending feasibility. These are dimensionless relative verification work proxies including inspection, test authoring and execution, not GHA minutes, not comparable/additive to implementation units. External/provider/device/signing waits cannot be estimated. Preserve exact-source runtime, physical and signed evidence tiers.

## Results

All 224 rows classified. 210 implementation-scored; 8 assurance/final-delivery and 6 conditional feasibility outcomes remain tracked separately, not waived.

| Estimator | Low | Midpoint | High |
| --- | ---: | ---: | ---: |
| Equal outcomes | 53% | 67% | 80% |
| Scope weighted | 46% | 61% | 75% |

Scope-weighted denominator 579 units, residual 143.25–311.05 (mid 227.15). First 19 core rows (O001–O020 excluding retired O003) equal-weight implementation band 65%–91% (mid 78%); illustrative narrow core only, not unified completion. Relative verification workload 421.25–737.25 units, plus six conditional rows and unpriced external waits.

| Class | Count | Total scope | Residual implementation units | Verification units |
| --- | ---: | ---: | ---: | ---: |
| I | 16 | 22 | 0–2.2 | 5.5–11 |
| Q | 32 | 40 | 0–8 | 20–40 |
| V | 36 | 96 | 4.8–28.8 | 48–96 |
| B | 69 | 209 | 31.35–94.05 | 156.75–261.25 |
| S | 30 | 112 | 39.2–84 | 84–140 |
| A | 12 | 48 | 26.4–43.2 | 36–60 |
| M | 13 | 46 | 39.1–46 | 34.5–57.5 |
| E | 2 | 6 | 2.4–4.8 | 4.5–7.5 |
| F | 8 | 32 | — | 32–64 |
| C | 6 | 12 | — | Unpriced |

| Dependency group from register | Scored rows | Scope-weighted band | Residual implementation units | F / C rows |
| --- | ---: | ---: | ---: | ---: |
| D0 | 46 | 57%–83% | 23.85–61.15 | 2 / 5 |
| D1 | 33 | 32%–64% | 33.85–63.95 | 0 / 0 |
| D2 | 9 | 48%–79% | 5.9–14.5 | 0 / 0 |
| D3 | 67 | 50%–80% | 33.3–81.45 | 0 / 0 |
| D4 | 15 | 41%–72% | 11–23.1 | 0 / 0 |
| D5 | 19 | 26%–53% | 26.6–41.6 | 0 / 1 |
| D6 | 6 | 47%–77% | 4.3–10.1 | 0 / 0 |
| D7 | 15 | 60%–88% | 4.45–15.2 | 6 / 0 |

### Calibration examples and material gaps

- O006/O009/O019: working Combined browser, durable profile store and uncertain-write journal; remaining trace/evidence dominates, not replacement. Additional-client profiles belong to O184. O074: #2688 implemented native VPN bind/hold/rotation; remaining emulator and physical routing proof. V.
- O100: #2678 installed verified reattachment and cold reopen; scattered multi-file search, second reattachment, mapped Delete and remote variants remain. S. O054: #2696 stopped RAR cleanup; extend ZIP/7z, destinations, multi-member and remote variants. B. O102/O103/O104: real Local relocation/rename/reclaim exists, substantial journal, provider and broader cleanup gaps. S.
- O176: hybrid creation and native root/peer oracle, v2-only and installed/remote tiers remain. O220: inspection merged; edit #2713 excluded. O205: pending magnet recovery merged; installed/process-death proof remains.
- O173–O175/O177: full end-to-end BEP52 identity/consumer migration remains despite checked native engine. O171 public pure-v2 intake missing. O178–O181 swarm merge is not cross-seed comparison. O184–O186 aria2/BiglyBT temporary read/queue paths are not durable profiles/full lifecycle. O094/O116/O156/O157 general byte delivery/synchronization/bridge remains.
- O027/O113/O114/O153: gated observation/notification/suggestions are not durable unattended intake/rules/webhooks/reroute. O214: mixed full-queue arbitration missing, independent of individual lifecycle controls.

### Maintenance

Do not create another executable work queue or require every feature PR to edit this snapshot. Re-estimate on a pinned main only when material progress warrants it, preserve stable IDs and distinguish scope additions or weight changes from progress. Reclassify affected rows using actual call paths and proof. Prioritize large ambiguous packages for direct inspection. Calibrate time estimates only against observed comparable active engineering effort separate from CI and external waits. A high index cannot waive a small safety defect or required acceptance gate.

## Individual assignments (all 224 IDs)

Read the named outcome in the pinned register for its exact source locator and residual criterion. The compact matrix lists each ID exactly once, by class and independently assigned weight. Apply the class band and weight from above to derive each row's residual units. No new status or requirements are assigned here.

| Class | Weight 1 | Weight 2 | Weight 4 |
| --- | --- | --- | --- |
| I | O002, O036, O055, O060, O067, O079, O095, O106, O110, O182, O183, O211 | O039, O049, O050 | O169 |
| Q | O021, O023, O026, O033, O047, O071, O084, O086, O091, O092, O101, O112, O117, O119, O120, O128, O129, O151, O170, O199, O204, O210, O212, O215, O216, O224 | O005, O024, O025, O146, O213 | O001 |
| V | O029, O057, O062, O081, O089, O133, O138, O142, O166, O167 | O012, O046, O132, O152, O154, O155, O164, O172, O203 | O006, O008, O009, O013, O015, O017, O018, O019, O038, O074, O076, O131, O147, O168, O205, O206, O207 |
| B | O022, O031, O032, O041, O063, O075, O078, O099, O163 | O004, O016, O037, O042, O043, O048, O053, O056, O064, O068, O073, O080, O083, O088, O115, O118, O135, O139, O162, O176 | O007, O010, O011, O020, O030, O035, O054, O065, O066, O070, O077, O082, O087, O096, O097, O122, O124, O130, O134, O137, O140, O143, O144, O145, O148, O149, O159, O165, O194, O195, O196, O197, O198, O202, O209, O218, O219, O220, O221, O222 |
| S | — | O034, O044, O069, O111 | O014, O027, O028, O040, O045, O052, O058, O061, O085, O090, O093, O100, O102, O103, O104, O113, O121, O123, O136, O141, O150, O153, O158, O160, O177, O208 |
| A | — | — | O059, O072, O098, O116, O156, O157, O173, O174, O175, O181, O185, O186 |
| M | — | O107, O109, O217 | O094, O108, O114, O161, O171, O178, O179, O180, O184, O214 |
| E | — | O051 | O105 |
| F | — | — | O125, O126, O127, O192, O193, O200, O201, O225 |
| C | — | O187, O188, O189, O190, O191, O223 | — |
