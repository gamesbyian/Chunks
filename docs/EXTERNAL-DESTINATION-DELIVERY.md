# External destination delivery for local torrents

**Owner-authorized implementation convergence (2026-12-22):** Reuse the actual verified DAV/SFTP delivery, receipt-bound retrieval/relay and independent publication owners for the missing supported source/target combinations. Extend common review/claim/progress/partial/uncertain/readback and batch output machinery where applicable, retaining exact provider identity, pin, consent, separate auth and byte proof. No second generic delivery executor or implicit synchronization/authority (O094/O116/O156/O157). See the [existing-owner convergence map](ARCHITECTURE.md#converge-existing-product-owners-during-functional-completion-2026-12-22). No additional release scope.

**Status:** Manual WebDAV delivery is available for eligible verified Local members. Manual WebDAV and SFTP copies, retrieval and copies between them take files up to 64 GiB; only media review of a delivered file stops at 8 MiB. Above 8 MiB nothing is held in memory: an SFTP upload is read back once, in full, under its final name, and a retrieved or passed-on copy waits in private cache. The dialog counts bytes submitted for upload and bytes read back separately. Confirmation requires complete verification. SFTP delivery and recovery require a trusted pinned OpenSSH host, a private 0700 folder under protected parents and a dedicated account. Only confirm if this installation is the sole writer. SFTP cannot detect another process using the same account. Chunks checks fresh file ownership against the folder and binds recovery to the original numeric owner. O094 and O116 in the [closure register](audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md) track the exact coverage. **Decision:** D-EXTERNAL-DELIVERY-20261030. Authority: [PRODUCT](PRODUCT.md), [UX](UX.md), [ARCHITECTURE](ARCHITECTURE.md), [STORAGE-AND-EXTRACTION](STORAGE-AND-EXTRACTION.md), [WORK-QUEUE](WORK-QUEUE.md).

**Whole-folder delivery when finished:** Local Details can hold one confirmed rule per transfer. Once every wanted file is complete, Chunks sends them to one new folder over SFTP, WebDAV or FTPS under their real names, up to 64 GiB per file, and reads every byte back.

- The rule and its progress are saved without a password. Each step is recorded before the server can act on it. After an interruption, files already read back are not sent again. An unfinished file continues after its bytes on the server are compared with this device's, over SFTP and on WebDAV servers that accept ranged uploads (seen with Apache). Chunks tests that with one small range on its own private file. Nextcloud and ownCloud take a large file in pieces when the address is the account's own `remote.php/dav/files/ACCOUNT/` folder. The pieces wait in that account's upload area. They cannot be read back, so a continued file is compared after the server joins it and before it gets its name. Other WebDAV servers get the file again from its start.
- **FTPS.** An address that starts with `ftps://` in the place of the WebDAV address is an FTP server reached only over TLS, for whole-folder delivery, standing rules and copies from a remote client. Port 21 is the default and is encrypted with `AUTH TLS`; port 990 is encrypted from the start. The certificate must be one Android trusts for that host. Without encryption for both the sign-in and the files, nothing is sent and the delivery stops; it never falls back to plain FTP. File connections go only to the address already checked and resume the first connection's TLS session, which vsftpd requires by default. An unfinished file continues after its bytes on the server are compared. FTP has no command that refuses an existing name, so Chunks looks for the name directly before it gives it to a file, and this server folder must have no other writer. Single-file delivery, retrieval and reading a client's files remain SFTP and WebDAV.
- An existing folder stops the delivery for review. A different file already at a delivered name is left as it is, the other files are still sent, and the delivery then lists every such file with its size and SHA-256.
- **Replace (O105).** After that review, chosen files can be replaced on SFTP, WebDAV and FTPS. Each is replaced only while it is still the exact file that was listed. Chunks uploads the new file first, moves the old one aside under a private name, reads the new one back, and only then deletes the old one. If the old file changed meanwhile, it is kept and its private name is shown. Every step is recorded first, so an interruption continues, and ending the delivery with **End and remove the unfinished file** gives an old file its name back. Nothing is replaced without this choice, including by standing rules.
- Apart from those chosen files, the only thing Chunks removes is its own unfinished upload. Ending a delivery can remove that file too, after a separate choice and with a sign-in.
- The password stays in memory unless the person asks to keep it. A kept password is encrypted with a Keystore key, works only for that exact confirmation and is erased when the delivery ends or remembered sign-ins are turned off.
- It runs while Chunks is open or its transfer service is running, and only while Local transfers are not privacy-locked. It retries a bounded number of times. The transfer, its files and its seeding never change.
- Before sending, v2 and hybrid files are checked against their pieces. A v1 delivery relies on the engine's completion check, so the readback proves the server's copy equals the file on this device.
- A delivered folder can be updated after a new confirmation: missing files are sent, existing ones are read back, and a different one is listed for the review above.

**A folder on this device or in a storage app (O094/O116).** The same delivery, standing rule, review and Replace also work with a folder chosen in Android's folder picker: an SD card, a USB drive, or a storage app such as a cloud drive. There is no password; Chunks keeps Android's access to that folder only while a delivery or rule uses it.

- Android does not promise that a storage app creates a new file. Chunks makes each file under a random private name and writes to it only when the app returns a file that was not listed before, has exactly that name and is empty. Otherwise nothing is written and the delivery needs review. It is renamed when complete and read back through the same app.
- Storage apps that cannot write, rename and delete are refused before any byte is written. A folder that already exists is never taken over.
- Characters Android storage cannot hold are written as `_`. Files that would then share a name are refused.
- An interrupted file starts again. Reading back proves what the storage app returns, not that a cloud drive has finished its own upload.

**Deliver every finished download:** Options → Automation can hold up to eight standing rules. Each covers the downloads on this device, in one folder or in one collection, that are still running, and those added later. For each one it sets up the delivery above, once, into a new folder with the download's name under the chosen server folder. Files chosen after that delivery finished are added to the same folder once they are complete.

- If several rules cover a download, a collection rule comes before a folder rule, and that before the rule for everything. A download has one delivery. A second download with the same name gets part of its torrent's hash added to the folder name.
- Downloads finished before the rule, and existing data that was only checked, are not sent. Files chosen after a delivery finished are not sent by the rule; use **Update the folder on the server…** in Details.
- The password must be kept, encrypted as above, because later downloads need it. It is erased when the rule is stopped or remembered sign-ins are turned off. If the server refuses it once, no other delivery of that rule tries it again until the person enters it again.
- Ending one delivery in Details is final for that download. Stopping the rule also ends deliveries that have sent nothing yet; one already under way finishes.
- If the saved rules cannot be read, nothing new is set up until they are cleared.

## Purpose and scope

A person running the **phone-local** torrent engine MAY choose a final destination outside phone-native download storage, such as an authorized Google Drive folder or an FTP/FTPS/SFTP server. Chunks SHOULD make the ordinary download-then-deliver journey feel seamless while preserving explicit, independently verifiable lifecycle states. The torrent execution environment stays **On phone**; the final destination is an independent **Place**. This is a secondary workflow, not the default destination or a reason to delay native download, rTorrent, safety or unified-UI release gates.

**First implementation:** stage payload bytes in a proven owned phone download location; after verified torrent completion and stable source readback, publish to the selected independent Place using a supported adapter. Do not assume that a SAF cloud provider permits direct torrent random writes or that remote RPC credentials imply filesystem access. Follow-up support for progressive per-file export may be considered only with proof of retention and full-piece dependencies. Direct cloud-backed torrent storage or cloud-backed seeding is **out of scope** unless separately authorized.

## Terminology and identities

- **Transfer job:** exact local environment ID + infohash, independent of data delivery.
- **Source:** owned, verified local torrent payload paths; may still be needed by the running client to seed.
- **Destination Place:** explicit provider/connection ID, stable authorized root and child path, tenant, permission generation and relevant capabilities. An FTP endpoint is a separately authenticated storage connection, not an rTorrent profile.
- **Delivery:** independent copy operation and journal keyed to source identity, destination identity, file manifest and revision; never the existing job-only Copy/Move Transfer command.
- **States:** torrent downloading, torrent complete, source stable/verified, delivery pending/in progress, destination verified, awaiting action, failed recoverably, verification uncertain, and cancelled. Torrent completion never implies destination delivery.

## User journey and UI states

1. **Add:** show the current per-environment default destination with optional **Change**. A secondary **Deliver files to…** action allows selection of a configured/authorized Drive or FTP-family Place; show the phone staging location and estimated capacity requirements in the review. Ordinary Add remains one step with no compulsory picker, account connection or new top-level tab.
2. **Preflight:** validate chosen destination capability and write permission, connection security, available local staging capacity and known destination collision policy. If a provider cannot be verified, offer a clear safe fallback (keep local/choose another destination) rather than promise direct delivery. Never silently downgrade FTPS/SFTP to unencrypted FTP.
3. **Transfer:** download and verify locally using the existing protected native path rules. Display **Downloaded** separately from **Delivered to [Place]**. Seed according to the existing named rule while the source is retained; never advertise that cloud storage itself is seeding.
4. **Delivery:** after verified stable source readback, copy through an adapter with resumable transport if supported; use a uniquely owned temporary destination object/name or provider-supported staging. Do not expose a partially written final file as verified. Report independent byte and file progress and clear user-action requirements.
5. **Completion:** verify destination length plus cryptographic content proof (hash or equivalent complete re-read) appropriate to provider capability; upload acknowledgement alone is insufficient. On unsupported independent readback, show **Delivered; verification unavailable** and retain source until a separately explicit user decision, never silently assert verification.
6. **Cleanup:** default **retain local source and existing seeding behavior**. Offer optional user-controlled **Stop seeding and remove local staged data after verified delivery**, with a separate explicit consent and native ownership/path revalidation. Never automatically remove torrent registrations, shared content, unrelated files, archives, or the only proven full copy. If local data is removed, seeding stops; cloud-backed seeding is not implied.
7. **Failure and restart:** offline, revoked Drive grant, expired login, disconnected FTP, full quota, conflict, cancelled upload and Android process death must preserve the journal and source. Reobserve destination state before resuming uncertain operations; do not blindly restart an upload or overwrite existing files. Offer **Retry delivery**, **Change destination**, **Keep files on phone** and **Cancel delivery**; cancellation leaves torrent and owned source intact.

## Settings and defaults

External delivery is opt-in per transfer and off by default. Remember recent Places only with the user's consent and do not migrate the local engine's default Place to cloud. No auto-delete default. Clearly separate delivery retry/connection preferences from seeding group policies. Credentials use secure scoped storage; no password/passkey in filenames, logs, analytics, error text or backup exports. FTP without transport security requires an exceptional explicit per-connection risk review if supported at all.

## Capability/security and architecture

Build on existing independent SAF publication and storage adapters, not on the libtorrent backing-store write path. Adapter contracts MUST declare read/write, resumability, atomic publish, readback/hash verification, size/quota visibility and permission/credential freshness individually; capability labels are not proof of success. A Google Drive SAF document provider may behave differently from the Drive REST API. Provider-specific API work requires its own permission/privacy review; never treat successful SAF picker selection as random-access write support.

Use a durable versioned DeliveryPlan/DeliveryJournal with exact file path mapping, source immutable manifest, current verified offsets, remote temp identifier/ETag where supplied, idempotency and crash recovery, and no secrets. Resolve destination collisions with explicit fail/rename/verified-reuse decisions, never silent replacement. Concurrency and IO budgets must avoid starvation of active torrent/Android foreground service work. No deletion on partial completion, uncertain command, unverified final copy or in-flight seeding references. Privacy lock and offline state must protect destination details and credentials.

## Acceptance matrix

| Scenario | Required proof |
| --- | --- |
| Normal multi-file local torrent → SAF Drive-compatible provider | Download/hash proof, stable native readback, complete independent publication and final reread/checksum |
| FTP/FTPS/SFTP destination | Correct isolated connection authority, secure transport policy, remote directory scope and upload/readback validation |
| Disconnected network, expired credential, provider revocation, quota full | Durable pending/uncertain state; exact-place reauthorization and resume without data loss |
| Android kill/restart/reboot mid-upload | Journal recovery and destination reconciliation; no blind overwrite or lost source |
| Pre-existing destination, path traversal, links, duplicate names | Explicit collision handling, no foreign byte mutation |
| Upload success but missing/truncated/corrupt remote content | Never mark verified; retain local copy; actionable retry |
| User cancels delivery or changes destination | No torrent/job mutation; no unauthorized remote deletion |
| Optional source cleanup | Separate consent, source ownership recheck, verified destination, seeding stop and no shared-file loss |
| 200% font, TalkBack, offline, simultaneous local+remote environments | Clear destination vs execution labels, distinct statuses, accessible controls |
| Capability unavailable | Honest Keep local/Choose another Place fallback; no pretend cloud-backed torrent storage |

**Evidence:** The [installed SFTP proof](https://github.com/gamesbyian/Chunks/actions/runs/50572224968) used Android API 35 and 37 emulators with a disposable OpenSSH account. Independent server reads checked recovered bytes and preserved partial files. A [second installed run](https://github.com/gamesbyian/Chunks/actions/runs/50574267302) exhausted the fixture account’s quota with free filesystem space remaining. On both runtimes the server verified the 65,536-byte partial file, then the complete 131,071-byte copy after quota release and Android process restart. The original partial and control file stayed intact. A [repeated interruption](https://github.com/gamesbyian/Chunks/actions/runs/50580233431) on both runtimes left two independently checked partial copies intact. The app records up to eight resume attempts, compares the longest acknowledged prefix with the verified source and creates a new exclusive stage. It refuses stale reviews and never reopens old stages for writing. A read-only progress check compares the final copy or longest acknowledged partial against freshly verified Local bytes without writing or confirming a receipt. After the attempt limit only final readback can complete a delivery. This covers that OpenSSH configuration. Other providers, physical handset recovery and accessibility remain to qualify.

The [two-provider installed test](https://github.com/gamesbyian/Chunks/actions/runs/50585898064) used one verified Local hybrid member on API 35 and 37. OpenSSH resumed from a staged prefix. WsgiDAV committed a conditional create before the response was lost. After restart, a fresh review recovered the WebDAV object with one GET and no second upload. The servers independently matched all 131,071 bytes. WebDAV used an HTTP loopback transport for the final hop. That test did not cover public HTTPS or production SFTP authorization.

## Dependencies and related artifacts

Preconditions: native collision and owned-file safety; reliable Add/Start/Stop/resume; verified stable local source; existing independent SAF publication provenance; clear local/remote environment identity; remote credential security; journal/retry infrastructure. These outrank optional provider expansion. Related: [STORAGE-AND-EXTRACTION](STORAGE-AND-EXTRACTION.md), [EXISTING-SERVICE-INTEGRATIONS](EXISTING-SERVICE-INTEGRATIONS.md), [EXTERNAL-FILE-ACCESS](EXTERNAL-FILE-ACCESS.md), [SPEC-COVERAGE](SPEC-COVERAGE.md), [WORK-QUEUE](WORK-QUEUE.md).

## Choosing which files are delivered

Every folder delivery and every standing rule can send all wanted files, only videos and subtitles, or only music. The choice goes by file name ending and stays with the delivery. A delivery with none of the chosen files sends nothing and says so; a standing rule skips such a download for good. Only a delivery of all wanted files counts as **Files delivered** in a saved task.

**Name the copies for Plex** gives the delivered copies the small documented changes of [the Plex name check](PLEX-FILENAME-REPAIR.md). The transfer keeps its own names and keeps seeding.

## Copying a server transfer's files to another folder

After **Find on this device** in the Details of a transfer on a connected client, **Copy these files to another folder** writes the found files to one new folder: in a place picked with Android's folder picker, or in an existing folder on an SFTP or WebDAV server. The source is the mapped folder, SFTP or WebDAV place that found them.

- Every block read from the server passes the torrent's piece check before it is written. Bytes at the ends of files in a partly downloaded v1 pack that cannot be checked are counted in the result.
- A copy to a server passes through this device without being stored here. Its password stays in memory. After a restart Chunks asks for it again, to continue or to remove the unfinished file.
- Writing, private names and reading back are those of a delivery to a picked folder or server. An existing folder of that name is never used, and nothing on the server changes.
- One copy runs at a time and others wait. It continues while the app is in the background. **Stop copying** keeps finished files.
- After a stop or a restart, a copy continues only when the files have been found again. Finished files are not copied twice. An unfinished file continues after Chunks has read back the part it wrote and found exactly its own bytes; the part of the server file before that is not read again. It starts again when those bytes differ, or when the app behind the folder, such as a cloud drive, cannot continue a file. A delivery from this device to a picked folder continues in the same way.
- Removing the folder mapping stops a running copy within about a second. **End this copy** removes only the unfinished private file.

### Copying every finished server transfer

**Options → Automation → Copy every finished transfer from a remote client** keeps one rule for each client folder that is already set up under **Files on this device**. The person chooses the folder here or on an SFTP or WebDAV server, the kind of files and the phone conditions; "Only on an unmetered network" starts on.

- The rule runs with the other saved-client checks while Chunks is open, for Transmission, qBittorrent, Deluge and rTorrent. It only reads the client. Two first checks record what is finished already, and those transfers are not copied.
- Each later finished transfer that is in that folder, or is moved into it, is found and piece-checked as in Details, then becomes one ordinary copy as above, in its own new folder. Finished, stopped and ended copies are settled and never start again. A copy that Android interrupted continues.
- **Also during background checks** lets the client's [background monitoring](EVENT-AUTOMATION.md#background-execution-and-recovery) run the rule too, where background handoffs are allowed. Those copies end with Android's check, which lasts some minutes. A large file continues from one check to the next. A transfer that made no progress there waits until Chunks is open, for example because the folder cannot continue a file.
- An unreachable server or folder is tried again, at most every half hour, and is not counted against a transfer. A transfer that fails five times without progress is given up with a message.
- A folder read over SFTP or WebDAV needs its password, and so does a server the copies go to. Each is sealed on this device like a standing delivery's, removed with the rule or with remembered sign-ins, and forgotten after its server refuses it once. The rule then stops and asks for that password.
- The rule is bound to the saved client's server and account. If either changes, it stops and must be set up again. Its record holds opaque references, not transfer names.
