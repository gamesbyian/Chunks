<p align="center">
  <img src="docs/design/approved/chunks-app-icon-readme-black.svg" alt="Chunks app icon" width="220">
</p>

# chunks.

**Your downloads have places to be.**

Chunks Torrent Client & Remote is an Android-native BitTorrent client and unified torrent management app, built around a simple idea: wherever your torrents live, they should feel like part of the same experience.

Download directly to your device with the powerful libtorrent engine, manage torrents on your remote clients and seedboxes, or bring everything together in one place. No remote account is required for local downloads.

> **In active development.** Chunks is not yet a production release or available on Google Play. The original client integrations have working, independently tested features; the expanded integrations and advanced capabilities are being delivered incrementally. This page describes the product direction as well as implemented work. See [current outcome register](docs/audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md), [coverage requirements](docs/SPEC-COVERAGE.md) and [release acceptance](docs/RELEASE-ACCEPTANCE.md) for the distinction between actual functionality and qualification.

## One app. Your torrents, wherever they are.

- **Download locally.** A native Android BitTorrent engine powered by [libtorrent](https://github.com/arvidn/libtorrent) through [libtorrent4j](https://github.com/aldenml/libtorrent4j), with magnet and .torrent intake, peer and web-seed transfers, file priorities, bandwidth limits and resume support.
- **Connect to your remote clients.** Manage multiple connections independently, with their own credentials, settings and download destinations.
- **Bring it all together.** Browse local and remote transfers in a unified list, or focus on one client at a time. Switching views never moves your files.
- **Add from anywhere.** A source-first Add experience for magnets, torrent files and links, with destination, client, file selection and Start preferences in one review.
- **Make the queue work for you.** Smart Seeding, Finish in Order, routing and bandwidth policies aim to give you more control over what downloads next and what keeps seeding.
- **Make your library yours.** Artwork and metadata, display aliases, collections, search, file inspection and optional archive extraction help make large queues easier to navigate.
- **Hand off a transfer.** Copy or Move a torrent job between eligible clients, with verified target registration and separately authorized source-job removal. These operations do not copy or delete the downloaded payload.

Features are capability-aware: the available controls depend on the actual client, its version and the permissions of your connection. Some of the experience above is still being completed or qualified.

## A growing family of supported clients

| Client | Integration status |
| --- | --- |
| This device (libtorrent) | Established native integration |
| rTorrent (including ruTorrent-hosted configurations) | Established remote integration |
| Transmission | Established remote integration |
| qBittorrent | Established remote integration |
| Deluge | Established remote integration |
| BiglyBT | Additional adapter in development; authenticated inspection and queue-control work |
| aria2 | Additional adapter in development; authenticated inspection and queue-control work |
| BitComet | Qualification underway; authenticated legacy reads demonstrated |
| µTorrent Classic | Windows package and protocol qualification |
| Synology Download Station | Planned; genuine DSM test access required |
| Vuze | Conditional candidate |
| µTorrent Web | Separate feasibility investigation |
| KTorrent and other maintained alternatives | Conditional candidates |

The first five integrations are the established Android baseline. The Android release includes the adopted client roadmap, with compatibility verified for each client's supported versions and operations. BiglyBT and aria2 currently use a temporary inspection experience while their saved connections are in development.

See the [protocol and client expansion roadmap](docs/PROTOCOL-AND-CLIENT-EXPANSION.md), [connection design](docs/SMART-REMOTE-CONNECTION.md) and [rTorrent compatibility matrix](docs/RTORRENT-COMPATIBILITY-MATRIX.md).

## More than a download queue

Chunks is designed for people who want control over their torrents without having to micromanage every file and connection.

A **Place** is a real download or library destination. A **Collection** is a way to group transfers without moving their files. A **display alias** lets you give a transfer a readable name without renaming its actual payload. Library copies and extracted files remain distinct from the originals you are seeding.

The broader roadmap includes full BitTorrent v2 and hybrid support, verified swarm merging to recover compatible data from different torrents, cross-seeding, portable transfer snapshots and additional remote client integrations. These are exciting directions, not blanket claims of finished support.

## Designed to respect your device, your files and your choices

Chunks prioritizes explicit control, independently verified operations and honest status reporting. A remote command is not treated as successful merely because a network request returned OK. Destructive operations require separate approval; uncertain outcomes are reconciled rather than blindly repeated.

The design includes per-connection privacy controls, optional metadata and artwork lookup, accessible touch targets, large-text layouts and TalkBack support. Mobile background transfers remain subject to Android and device-specific limits. Physical-device, storage-provider and accessibility qualification is ongoing.

## Free to share

Chunks is intended to be distributed freely, without sale or royalties. It builds on the work of the BitTorrent ecosystem, and preserves the applicable licenses and attribution of upstream projects. Final distribution licensing and provenance review are still in progress. See [licensing and attribution](docs/LICENSING-AND-ATTRIBUTION.md).

## Follow the project

Want to see where Chunks is headed, report a problem or explore the implementation?

- [Product specification](docs/PRODUCT.md) and [user experience](docs/UX.md)
- [Expanded protocol and client roadmap](docs/PROTOCOL-AND-CLIENT-EXPANSION.md)
- [Current feature coverage](docs/SPEC-COVERAGE.md) and [test evidence](docs/QUALITY-LEDGER.md)
- [Active work queue](docs/WORK-QUEUE.md) and [release checklist](docs/RELEASE-ACCEPTANCE.md)
- [Issues and feedback](https://github.com/gamesbyian/Chunks/issues)

## Build and contribute

Use JDK 17, Android SDK and Gradle 9.3.1, following the [build guide](docs/BUILD.md).

```sh
gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug
```

This produces a debug APK, not a signed production release. For installer distribution and signing status see [release issue #10](https://github.com/gamesbyian/Chunks/issues/10).

Contributors and engineering agents should start with [AGENTS.md](AGENTS.md), the [documentation index](docs/INDEX.md) and the [documentation standard](docs/DOCUMENTATION-STANDARD.md). Check repository-local documentation links with:

```sh
python3 tools/check_docs.py
python3 -m unittest discover -s tests -p 'test_docs_check.py'
```

Use [approved public torrent fixtures](docs/PUBLIC-TORRENT-FIXTURES.md) and respect the [authorized testing boundaries](docs/SEEDHOST-REMOTE-TESTING.md). Never publish credentials, cookies, tracker passkeys or sensitive torrent details.

The [previous project overview](docs/archive/README-2026-10-29-preconsolidation.md) is retained for historical traceability. The public product identity follows the [branding contract](docs/BRANDING-AND-APP-IDENTITY.md).
