# Development handoff

Follow [AGENTS](../AGENTS.md) and the relevant [active work package](WORK-QUEUE.md#dependency-first-completion-dispatch). The [outcome register](audits/V1-COMPLETION-REGISTER.md) and current source establish actual progress. Inspect live product PRs for unique work and overlapping interfaces; do not duplicate working paths.

## Current restart — December 26, after the six priorities of December 25

**Progress:** see the [canonical functional scoring projection](audits/V1-COMPLETION-REGISTER.md#functional-completion-measurement-active-baseline-2026-12-22). Check live main for newer work.

**Owner direction:** one Claude agent owns remaining product development and integration, and keeps the register and this handoff accurate with each merge. Finish adopted v1 behavior. Do not start a reliability campaign, an atlas, a physical test campaign or speculative extensions. Prefer production changes and proportionate targeted checks.

### Done in [#3964](https://github.com/gamesbyian/Chunks/pull/3964)

1. Recovery: late decryption is dropped, forgetting is gated, certificate rollback and overlapping saves are safe (O087, O148).
2. Selected-file search covers aria2 and BiglyBT (O202, O008, O185, O186).
3. Smart and late routing cover BiglyBT, and folder, kind and private flag conditions (O152, O153).
4. The identity consumers were traced. Completion records, stall watches and labels no longer shorten it, and v2 and hybrid qBittorrent jobs can be run, queued, moved, renamed and deleted with their files (O104, O174, O177).
5. Native Add limits of aria2 and BiglyBT follow the clients. Finished BiglyBT jobs can be renamed and moved (O185, O186, O102, O103).
6. Settings have typed controls, scopes, search destinations and a comparison with the defaults of a new installation (O121, O134, O150).

7. The remote full-queue review can delete a transfer's files (O214), releases are in the action history (O077), running limits work on qBittorrent 4.6.3 (O043), Local Add names another app's .parts file (O158), and BiglyBT restore is proven on a real client (O122).
8. A remote command sent before the receipt journal was attached no longer blocks every later command in that process (O019).
9. Whole-folder delivery, standing rules and copies from a remote client can go to an FTPS server (O094). `FtpsFolderDeliveryTest` runs against its own TLS server, and against real ones named in `CHUNKS_INTEROP_FTPS`; vsftpd 3.0.5 with session reuse required and pyftpdlib 2.0.1 pass.

Checked in source and recorded as met: split nested extraction (O053), byte check after a remote move (O102) and batch queue moves (O137). #3960 has nothing left that main lacks.

### Next

Take the rows below 4/4 in the register one at a time. Check the stated residual against production source first, because several are restated from older records. Then finish it, or record the client limit that prevents it. Not yet compared with source: O006, O019, O059, O081, O162, O171–O175, O178–O180, O222 and O223.

### Deferred by owner

Physical phone testing, visual atlas generation and long trials remain deferred while software development continues. Preserve specific device/API/Keystore/picker/permission/background cases in the QA handoff. O059, O090, O107/O108/O109 and appropriate O145 portions need external permission/provider/public host; O187/O188/O191 and other assurance/conditional decisions need their actual recorded prerequisites. Do not inflate software work to fill an external dependency, or close release obligations on the strength of functional credit. When no further source work remains, report concrete unresolved gate IDs, exact blocker, minimum owner action and which tests will demonstrate closure.


## Verification and closeout

Follow [AGENTS](../AGENTS.md) and the active queue. Preserve consequential proof and integrate safe slices. Earlier handoffs and exact historical evidence are available in the [immutable previous document](https://github.com/gamesbyian/Chunks/blob/f788594532ab16098f891f323c02a4bd55a4e0ce/docs/NEXT-PUSH-HANDOFF-2026-11-08.md).
