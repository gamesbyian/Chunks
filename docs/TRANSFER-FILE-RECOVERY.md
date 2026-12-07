# Find existing files and restore a broken transfer

Local Details supports rediscovering and reattaching a moved whole folder. It also compares a selected renamed file with the exact stopped v1 transfer. Per-file relinking and remote recovery are open. Governing documents are [PRODUCT](PRODUCT.md), [UX](UX.md), [ARCHITECTURE](ARCHITECTURE.md), [SECURITY](SECURITY.md), [STORAGE-AND-EXTRACTION](STORAGE-AND-EXTRACTION.md), [UNIFIED-ENVIRONMENTS](UNIFIED-ENVIRONMENTS.md), and [RTORRENT-COMPATIBILITY-MATRIX](RTORRENT-COMPATIBILITY-MATRIX.md).

## User goal

When files backing an existing torrent have been renamed or moved **outside Chunks** (FTP/SFTP, ruTorrent, shell, file manager or another client), offer **Find files to restore transfer** from broken/inaccessible transfers, transfer details, file tree and optional multi-select repair wizard. Reconnect original torrent job to surviving data *in place*, without reverting user filenames, forcing full download, creating needless duplicates, deleting content or changing the torrent's infohash. This is a companion to rename-without-breaking: the earlier action is proactive; this one repairs external drift. Unrelated server outages, permission failures, unchecked pieces and missing bytes must not be mislabeled as path breakage.

## Diagnose before assuming

Read the exact environment/profile, torrent infohash, original metainfo file entries, file indices, lengths, offsets/piece hashes and current engine effective paths/mapping, download directory, file selection and expected completion. Use read-only freshness/capability probes. Signals include missing backing paths, engine I/O errors, vanished files and external renames/moves; error alone does not prove displacement. Separate **offline**, **authentication/permission**, **storage error**, **path mismatch**, **unverified content**, **missing bytes**, and **unknown**. Do not scan arbitrary remote filesystems or private sibling profiles without explicit user-selected authorized roots.

## Recovery wizard

1. **Find:** Present old expected path and file counts with exact local/remote identity. User picks a new directory/root or authorizes a bounded search within selected Places. Search for plausible relocated/renamed files from safe filename similarity, retained technical tags, size (including partial sizes), known directory movement, companion files and safe indexed metadata. Never rely on basename alone. On remote seedboxes require a *separate, proven* file listing/stat/read capability (SFTP, authorized provider FS, etc.), not just rTorrent XML-RPC.
2. **Match:** Explain per-file candidate, observed path, size, evidence and ambiguity. Distinguish plausible/likely from **verified**. Validate content by hashing against torrent piece hashes or v2 per-file hashes as applicable, respecting v1 pieces that span file boundaries, pad files, holes, sparse/incomplete data and differing piece completion. Optional bounded probes reduce candidates; they do **not** certify a file. A size match, name similarity, or byte sample never establishes full torrent integrity. If no authorized read or hash access exists, offer manual guidance/metadata-only candidate selection but **do not claim restored data**.
3. **Plan:** Build stable file-index → effective backing-path map; offer whole-root rebasing for folders moved together and per-file mapping for differently renamed/moved items. Show changed **engine mapping** separately from physical filesystem operations. Prefer a non-mutating path rebind. Alternative explicit safe hardlink/reflink or file copy into expected layout only if authorized and supported; hardlinks share writable data. Never force original naming, overwrite, relocate or delete user files by default.
4. **Apply:** Gate on exact engine version/API compatibility and filesystem backing. Stop/quiesce the affected torrent as needed; checkpoint relevant state (mapping, directory, selections/priorities, fast-resume, stop/started state) and perform capability-proven rebind or carefully reviewed alternative. Revalidate identity and paths immediately before execution. rTorrent `d.directory.set`/related variants primarily address compatible root changes and have version-/single-vs-multifile semantics; don't assume support for arbitrary file-index mapping. rTorrent RPC success does not prove bytes or path mapping. No blind use of generic RPC as a filesystem API.
5. **Verify:** Perform engine readback and actual hash/piece recheck, observing finish/error; recheck may pause network participation and take time. Resume only after the mapped, verified surviving pieces are recognized and user policy permits; incomplete torrents continue downloading genuinely missing pieces. Preserve download/seed history and priorities where feasible; show exact number of verified pieces, selected missing bytes and remaining failures. An interrupted or uncertain action requires journaled read-only reconciliation before any retry.

## Implemented: Local whole-folder move (2026-12-04)

- **Find (read-only).** In canonical Details, a STOPPED Local job with known files offers **Find moved files (read-only)** (`LocalMovedFolderFinder`, `LocalTorrentEngine.findMovedFolder`).
  - It searches only the shared Downloads folder (which holds Chunks Downloads) and Chunks' app and SD card folders.
  - The breadth-first search allows up to 4,000 folders, 50,000 listed entries, depth 6 and 8 candidates. Cancelling discards any late candidate. [Installed cancellation](https://github.com/gamesbyian/Chunks/pull/2450#issuecomment-7479898525)
  - It reads folder listings and file sizes only, and never follows a link outside the searched Places.
  - If any declared file is still in the job's folder, the result is *not moved* and nothing is offered.
  - A candidate folder must contain the torrent's own top-level name.
  - No file may be larger than expected, of the wrong kind, or a link out of the candidate.
  - Each candidate reports how many files were found and how many are at full size. Names and sizes are labelled as not proof.
- **Apply (explicit confirmation).** A separate confirmation calls `rebindMovedFolder`.
  - It first revalidates the reviewed scan: files must still be absent from the original folder, and present files must keep the same size and modification time.
  - It then calls libtorrent's `move_storage` with `reset_save_path`, which changes only the save folder; no file is moved, renamed, created or deleted.
  - The new folder is read back and saved to resume data.
  - Apply checks the original registration and Place. It reserves the reviewed destination before dispatch and retains the original claim until the new Place is confirmed. An uncertain change retains both claims and keeps the transfer stopped.
  - Any change since the scan refuses the rebind. An unconfirmed readback is reported as uncertain and is never retried or followed by a check.
  - The action runs inside the shared Local mutation fence.
- **Verify.** The same action then runs the stopped recheck. The job stays stopped, and the person sees the verified percentage.
- **Evidence (JVM).** `LocalMovedFolderRebindEngineTest` uses real libtorrent:
  - **Rebind of a seeding job:** after its two-file folder is moved, the scan and the rebind leave every file's size and modification time unchanged, and the old folder is not recreated. The recheck verifies 1,000,000 ppm. The new folder survives an engine restart and the job seeds again.
  - **Corrupted copy:** a same-size corrupted copy rechecks below 100%, so the check really reads the moved bytes.
  - **Refusals:** a file changed after the scan refuses the rebind, and a running job is refused.
  - **Other tests:** `LocalMovedFolderFinderTest` covers not-moved, partial, oversized, wrong-kind, link-escape, bounded and cancelled searches. `LocalMovedFolderRecoveryTest` covers the UI order: scan, choose, confirm, rebind, recheck; refusal; uncertain without a check; and the fence.
  - **Invariant controls:** `moved-folder-rebind-skips-revalidation`, `moved-folder-finder-follows-link-out` and `moved-folder-uncertain-then-checked` are all KILLED.
- **Installed evidence.** The Android case applies a checked rebind, refuses a competing destination reservation, rechecks the stopped transfer to 100%, and seeds in the same session and after restart. Physical storage visibility for files moved by other apps and TalkBack remain separate tiers. [Installed recovery](https://github.com/gamesbyian/Chunks/pull/2459#issuecomment-7482548873)

## Implemented: read-only Local renamed-file comparison

For a stopped v1 transfer, **Check a renamed file…** compares the selected Android document against every piece covering the chosen file. A multi-file transfer offers members whose pieces need only that document and declared zero padding. The check confirms the exact native registration, Place and file identity before returning. The result describes matching bytes, differing bytes, a changed transfer or an unavailable read. It carries no rebind or Start authority.

**Check with a sibling document…** offers a wanted file whose covering pieces need bytes from exactly one other physical member. Choose the renamed document and the named sibling explicitly. The check reads the necessary sibling range and requires all covering pieces to match. An unsupported layout, wrong sibling bytes or a changed transfer refuses the match. A successful comparison leaves the transfer at its current Place.

Three named Android cases passed with a real fixture provider and injected picker results. They cover the single-file comparison, the independently verifiable multi-file comparison, and the shared piece with an explicit sibling, including wrong-byte refusal. The system picker UI, physical providers and padding have separate evidence. [Sibling comparison qualification](https://github.com/gamesbyian/Chunks/pull/2481#issuecomment-7490525899) · [Earlier comparisons and padding proof](https://github.com/gamesbyian/Chunks/pull/2469#issuecomment-7485930261)

## Engine distinctions

- **Local Arvid libtorrent4j.** Treat `rename_file` as a physical file operation. Use `reset_save_path` only for a reviewed whole-folder rebind. Cold admission preserves the saved record and declines native file maps. The pinned native library can recheck mapped bytes but loses a nested mapped path on resume export. Before enabling per-file relinking, prove exact persistence, effective-path reservation, review and destructive readback. [Cold admission](https://github.com/gamesbyian/Chunks/pull/2456#issuecomment-7480839942) · [Native persistence probe](https://github.com/gamesbyian/Chunks/issues/7#issuecomment-7484155414)
- **Remote rTorrent:** versioned `d.directory.set`/`d.directory_base.set`, stop/close/start and hash-check sequences may restore an entire moved directory when its internal names still match. Different file names and arbitrarily scattered file paths need verified per-file mapping support or a filesystem capability that safely presents the required original names (such as user-approved hardlinks in a compatible filesystem). Standard XML-RPC cannot be assumed to relink any arbitrary file. Capability-test the actual seedbox instance and protect exact numbered instance/tenant boundaries.
- **FTP-only:** naming/listing may be possible but no engine rebind or hashing authority; an FTP directory rearrangement is *not itself* sufficient to guarantee restoration. Never claim success based on successful FTP file operations.

## Local per-file mapping admission

Bind the exact stopped registration, trusted metainfo, Place and native file indices to one `LocalEffectivePayloadRoster`. Retain declared offsets, lengths and padding for verification. Resolve only reviewed relative backing paths. Enter a mapped registration only after the native dependency preserves both inside-torrent-root and outside-torrent-root paths within the Place. Check the entire map against native readback. Refuse escape, collisions, padding edits, symbolic-link entries and changed registration or Place. Reserve the effective roster before registering the target and retain existing claims through uncertain outcomes.

Use the same roster for stopped recheck, Details/inspection, publication, payload ownership and removal. A selected Android document needs a verified mapping to the actual native backing within the approved Place. Complete piece verification across any required sibling boundaries before offering a reattachment. Apply only a reviewed, journaled mapping change with no physical rename and keep the registration stopped through independent verification. A native cleanup error remains a failed native outcome even if the effective payload paths are independently absent. Verify declared-name canaries and competing jobs separately before allowing Delete data.

## UX and safety rules

- Default read-only **Scan/Preview**. Highlight *found files*, *strong candidates*, *content-verified*, *relinked*, and *resumed* as distinct stages. Explicit confirmation before engine changes, hardlinks/copies or any potentially mutating filesystem operation; display estimated I/O/time where measurable and never invent progress.
- A one-tap suggested root fix is allowed only after the matching path relation is proven and subsequent verification is still required. Batch repair groups compatible candidate moves, isolates errors per transfer and prevents cross-torrent/path contamination. Shared files and duplicate candidates require explicit accounting. Preserve aliases, Plex-oriented user names, external filename modifications and metadata separately from torrent's immutable infohash and original entries.
- No files deleted, overwritten, renamed back, or re-downloaded as a *repair side effect*. Normal subsequent downloading of genuinely absent pieces requires user-visible intent. Avoid filesystem-wide hashing without bounded scan budgets, cancellation, symlink containment, root allowlists, privacy lock and resource controls.
- Security: local SAF/provider grants and remote ACL, TLS/SSH host validation, exact authorized Place scopes, secret isolation, path traversal/symlink escape protection, adversarial filename sanitization, journal persistence and reconciliation. Do not use a broad elevated helper for ordinary rTorrent control.

## Acceptance

Fixtures: unchanged folder relocated under another parent; single-file torrent renamed; multifile torrent with one episode renamed and others moved; directories split; Plex-style minimal rename with codec/release group preserved; partial pieces; duplicate names and sizes with different hashes; v1 cross-file pieces; v2 pieces; encrypted/no-read remote; server unavailable; unexpected user writes during scan; shared hardlinks; failed RPC after write; interrupted restore; same-hash jobs in two server profiles. Unit tests assert zero automatic source mutations and abstention on ambiguity. Local engine tests prove resume/seed after hash recheck. Remote testing requires approved nonsecret instance, exact version/RPC/FS access evidence, seedable public fixtures, and genuine post-repair peer/hash behavior. All physical acceptance and current coverage belong in [SPEC-COVERAGE](SPEC-COVERAGE.md) and [QUALITY-LEDGER](QUALITY-LEDGER.md).

## Companion: recovering pre-existing bytes during a *new* local Add

For a new/re-added local torrent encountering partial files in the selected Chunks Downloads Place (including files from another client), follow [FOREIGN-PARTIAL-TORRENT-RECOVERY](FOREIGN-PARTIAL-TORRENT-RECOVERY.md). This is distinct from repairing paths of a currently registered broken job. Reuse the same exact-path verification, evidence labels and safe rebind/rename constraints, but do not launch the existing-job repair wizard automatically during ordinary Add. Never allow newly initialized/stale fastresume bits to suppress real verification of imported data.
