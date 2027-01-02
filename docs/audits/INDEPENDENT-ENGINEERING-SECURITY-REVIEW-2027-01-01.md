# Independent findings, recorded before consulting historical reviews
Revision 57e3a13a9b4fdcd6250b697a37861c608ad20c9f. Read so far: AGENTS.md, SECURITY.md, source, build, workflows, CI run history.
NOT read: docs/V1-ENGINEERING-CONSOLIDATION.md, docs/audits/*, *AUDIT*, *REVIEW*, handoffs, chunks memory.

F1 HIGH resume store latches after one failed commit; no in-process reopen; rows identityUnresolved; Remove refused; checkpoints silently lost. LocalResumeDatabase 43/266/304/487, engine 3?? 
F2 HIGH-impact/LOW-likelihood rTorrent keep-files erase skips custom5 pending-deletion guard unless discovery has run AND adapter is legacy hooks. RTorrentRemote 1550.
F3 HIGH process: installed Android nightly red 17/17 scheduled runs; JVM nightly 1/17 green; merges need compile only; no required checks in ruleset.
F4 MED no WakeLock/WifiLock for FGS downloads: needs device measurement.
F5 MED rTorrent reads always unauthenticated first: 2 requests per authenticated read.
F6 MED LocalTorrentEngine 10,269 lines, one monitor; readbacks up to 5 s under it; SQLite EXTRA commit under handles monitor on alert thread.
F7 MED composables 1.4-1.6k lines; register counts 397/311 above advisory and no failure.
F8 MED one SCC over all 21 packages; root package 744 files.
F9 MED secret-bearing live workflows use mutable action tags.
F10 LOW chosen language pack parsed on main thread at every process start.
F11 LOW plaintext password share copy retired only after 1h AND next start/export.
F12 LOW alert listener/engine holder lock held through cold restore.
Strengths: transport pinning, no trust-all, sealed vaults fail closed, isolated archive decoders, double-read delete preflights, journal-before-write receipts, verification-metadata checksums, reproducible native pins.
