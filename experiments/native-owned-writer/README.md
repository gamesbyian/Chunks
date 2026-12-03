# G0 native non-clobbering writer: executable experiment

> **CI archived (2026-12-03, [D-A2611-04-FOUNDATIONS-20261203](../../docs/DECISIONS.md)):** `native-owned-writer-experiment.yml` is now in `docs/archive/workflows` and no longer runs. Results below are historical. Requalify against the current runner image before citing any of them. The path-selected `native-owned-android-link.yml` gate still runs.


> **Experimental history only (2026-10-31):** #568 is closed as superseded for conventional selected-root torrent regular payload overwrite; this custom native writer is **not a shipping prerequisite**. Preserve this research for actual unrelated path/alias hazards, not to relaunch a blanket non-clobber release gate. App-private metadata belongs to #865 and physical Android acceptance to #5. The dated instructions below are historical.
**Experimental. Not linked to the Android app or libtorrent.** This module investigates the actual #568 writer-level boundary. Direct public Downloads and SD are targets to retain, not functionality to permanently abandon.

Run: bash experiments/native-owned-writer/test.sh --sanitizers

The earlier 22-case prototype passed a local C++17 and ASan/UBSan run on October 30. The current tree defines **27 regression scenarios** across two native suites, including subsequent ownership-token and non-mutating read protections. **The 26-case exact-head result is not yet confirmed; its GitHub CI is pending.** Cases include an already-existing foreign file, symlink parents, live file/root/ancestor replacement, hardlink alias, corrupt receipt, invalid path, overflowing offset, receipt collision, concurrent same-path Create (exactly one winner), and durable reopen. The multi-file suite exercises multi-file piece offsets, cross-file preflight, padding that never creates a file, preserved foreign contents, resumable absent-file reservations, file-as-parent alias refusal and readback from durable receipts. This is not BitTorrent traffic, Android FUSE, API29/API35, or physical-device evidence.

## Android private-receipt publication without mutable temporary pathnames

Production Kotlin diagnostic tests saw `Files.createLink` denied with
`AccessDeniedException` on both API29 and API35. The first candidate in
#816 retained a named `.tmp-*` pathname, making `linkat` source resolution
and `unlinkat` cleanup vulnerable to same-UID post-create substitution.
Independent review caught both gaps; this revision **eliminates named
staging and pathname cleanup entirely**.

Where supported, `openat(O_TMPFILE)` creates an **unnamed descriptor-held**
private receipt stage. After `fsync` of its data, `linkat(stage_fd, "",
dir_fd, id, AT_EMPTY_PATH)` publishes exactly the pinned inode without
replacing an existing claim. The code verifies both descriptor and final
inode identities and forces the parent directory. Closing a failed anonymous
stage implicitly drops that inode without resolving a mutable pathname.
If anonymous staging or descriptor publication is unsupported/denied for
a recognized capability reason, exclusive
`openat(O_CREAT|O_EXCL|O_NOFOLLOW)` creates the **final** name directly,
and a checked file+directory fsync and exact inode comparison are required.
Unexpected errors and an existing final name always refuse. If a crash
interrupts direct publication, the partial finalized receipt stays corrupt
and UNKNOWN until explicit recovery; no cleanup guesses file ownership.

Native host regression now injects a foreign hardlink at the attempted
descriptor publication boundary and rejects *any* named-temp `unlinkat`
during receipt creation. Separate negative tests retain foreign payload and
final-receipt contents, plus verified positive owned readback. An
`LD_PRELOAD` fixture denies anonymous descriptor publication in the real
libtorrent peer session; it must still complete genuine positive traffic
and reject planted foreign paths. These are host experiments, never Android
FUSE/SD/SAF acceptance. No production JNI replacement is included.

## Reason for the native seam

The current checked Start and Java path guards are time-of-check observers. Native libtorrent can still open and overwrite names after the checks. P0 #715 and #733 reproduce these failure modes. libtorrent 2.1's actual extensibility point is the session-level disk_interface configured via session_params.disk_io_constructor, not a Java wrapper around default mmap/POSIX async_write.

Binding check: libtorrent4j 2.1.0-39's upstream swig/libtorrent/session_params.i explicitly ignores disk_io_constructor. Its %extend session_params currently exposes only set_posix_disk_io_constructor() and set_default_disk_io_constructor(). The 2024 upstream issue aldenml/libtorrent4j#269 requesting a custom disk_interface is still open (checked 2026-10-30). Merely defining a second Android .so cannot change the already-linked libtorrent4j session's native constructor; a maintained rebuilt JNI/SWIG binding/fork is necessary for direct integration.

Upstream contracts:
- https://www.libtorrent.org/reference-Custom_Storage.html
- https://libtorrent.org/reference-Session.html
- https://libtorrent.org/upgrade_to_2.0-ref.html
- https://libtorrent.org/upgrade_to_2.1-ref.html

## What the prototype does

- New payload: pins root + parent directory descriptors and opens the file with openat(O_CREAT|O_EXCL|O_NOFOLLOW). It refuses any pre-existing file, parent symlink, unknown layout or multi-hardlink file.
- Receipt: commits a private, synced record bound to transfer/file mapping commitment and exact root/parent/file device + inode. It claims publication with linkat rather than a replacing rename. On uncertain publication, it leaves bytes untouched for recovery.
- Stopped Add before first file: durably reserves prospective relative paths in private pending receipts without creating payload files. After process restart, such a file can be created only when the pending claim matches the original directory identities and its physical path is still absent. A planted foreign file is refused by exclusive creation without touching bytes.
- Reservation creation compares the saved root and parent identities to the same pinned descriptors used for exclusive payload creation. A host linker-interposition test replaces each directory while the pending receipt is read; the operation refuses the replacement. A race after pinning can still leave an empty orphan and both pending and finalized claims needing recovery. The test does not establish Android/FUSE behavior or solve hostile concurrent hardlinks.
- Restart: requires the original private receipt, the caller's exact mapping commitment, matching stable inode/device identity **and an independent 256-bit random creation token stored in a persistent user xattr**. An inode number may be recycled following deletion. Missing/changed xattr, incompatible filesystem, stale receipt or unknown permissions refuse rather than assuming ownership. Never infers permission to adopt by matching file names, sizes or hashes.
- Read-only file checks and seeding cannot create missing payload or publish receipts. Only an independently admitted write can use exclusive creation from an existing reservation.
- Read/write/flush: uses the original pinned file FD. Revalidates the named root, intermediate parent directories and actual file inode before and after IO; refuses unrelated path substitution. No payload deletion or automatic repair.
- Piece-offset routing: each cross-file operation opens all affected files before the first piece write. Padding files consume logical byte offsets and read as zeros without creating physical payload. Zero-length metadata entries do not receive writes. This is a lightweight mapping experiment, not a full libtorrent piece cache, v2 hash engine or SAF implementation.
- Inputs: strict relative paths and lowercase 64-hex identifiers. The caller MUST derive the receipt ID as a collision-resistant digest of **physical environment/Place + normalized relative path only** (independent of torrent identity), enforcing exclusive cross-transfer path claims. The mapping commitment MUST separately bind that same path claim to the exact torrent infohash, file index, expected size, metadata and reviewed admission. Reusing a path for a distinct torrent must refuse at reservation, even before any payload exists. The primitive checks only the supplied digest shapes, so a production bridge MUST compute and enforce these identities itself rather than trusting a Java caller. The receipt directory MUST be private. Direct writes to Android public Downloads/SD require actual persistent-xattr capability, durable directory fsync, non-replacing operations and device acceptance. Otherwise the safe route is app-private staging plus separately verified no-replace publication without losing the user's selected destination.

## Still required for production

1. Implement a complete, maintainable native libtorrent4j/NDK extension for libtorrent 2.1 disk_interface (including async read/write/hashing/check, priority, sparse/part files, move, abort and callbacks on the proper thread); do not delegate an unprotected write to the default backend. Evaluate ABI, fork maintenance and distribution before changing production.
2. Prove durable receipt/journal and inode identity for every file on Android public Downloads, Android 10 permission boundary, scoped Android/FUSE, supported SD Places and verified random-access providers; fail closed on unsupported filesystems. Treat concurrent hostile hardlink creation as a separate unsolved adversarial case, not proved safe by these point checks.
3. Reproduce #715/#733 real-peer destructive witnesses against the new custom native implementation with independently verified foreign SHA-256 unchanged, and positive payload SHA-256, CACHE_FLUSHED, re-seeding, process death and reinstall. Run exact-head API29/API35, actual handset, permission loss, provider and no-space failures.
4. Reconcile #748/#750/#755 provenance and active-priority work. The private-only candidate #765 is containment, not the final product design. Keep issue #568 open until integrated Android writer-level proof and independent review.

The experiment is intentionally isolated from the engine/Compose lanes to avoid interfering with agents or claiming release readiness.
