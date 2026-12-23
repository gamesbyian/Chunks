# Chunks distribution, public-domain intent and third-party attribution

**Status:** owner direction recorded 2026-11-05; project-wide binding intent, implementation/license release audit pending. **Decision:** [D-FREE-DISTRIBUTION-AND-PROVENANCE-20261105](DECISIONS.md). **Scope:** source repository, Android APK, included libraries, downloaded or bundled art/fonts, test fixtures and any future platforms.

## Owner's intent

Chunks is to be shared **freely**, without sale, royalties, proprietary control, an asserted exclusive economic interest or an attribution/ownership claim by the owner over work that can legally be relinquished. The project will accurately preserve credits for the people and projects that actually authored upstream material, and comply with their applicable license terms. The owner does not require personal credit or credit as the sole author. Do not add copyright, branding or commercial exclusivity assertions in the owner's name just because a packaging template expects one.

**Practical legal boundary:** copyright and authorship can arise automatically by operation of law; an owner cannot waive rights belonging to other contributors, upstream projects or artists. A free download and a gracious attribution are not substitutes for fulfilling a copyright license. Source and artifacts cannot accurately be described as *entirely public domain*, *all Unlicense* or *all owned by Chunks* until the repository and all included material have been audited and their permissions established.

## License posture and options

- **First choice for independently owned original Chunks material, once ownership/contributor consent is verified:** public-domain dedication with the [Unlicense](https://opensource.org/license/unlicense) (SPDX Unlicense), which includes a public-domain dedication and a permissive fallback. [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/) is another possible dedication to evaluate. Preserve notices on any files for which only specific licenses were granted.
- **For any imported GPL-3.0 code from Flood, Transdroid or Electorrent:** investigate exact files, copyright holders, modifications and combined-work compatibility; distributing a combined covered work can entail GPL licensing terms, complete corresponding source and required notices. Merely naming an upstream project in credits does not suffice. A GPL-compatible distribution is consistent with free and nonproprietary intentions, but may constrain what downstream redistributors must do. Do not import GPL code before reviewing the actual distribution impact.
- **For already-included and other third-party libraries/assets:** comply per dependency/file and preserve SPDX metadata, LICENSE/COPYING, NOTICE, modification notes and any legally required source offer; some dependencies may impose incompatible requirements. Fonts, icons, posters, metadata provider images and user-supplied torrents have separate provenance and use rules. No blanket project-wide license erases those distinctions.
- **Original vs combined result:** a public-domain dedication of eligible new original components can coexist with third-party portions under their own licenses. The exact licensing status of a binary/combined derivative may differ from that of its standalone original parts. Choose the release packaging language only after dependency audit, not by treating all of the repository as owner-authored.

**No definitive root LICENSE has been added by this documentation change.** At the time of this review the repository lacked a root LICENSE, UNLICENSE and COPYING file. This is an outstanding distribution governance task, not evidence that existing code is public domain or that copying is unrestricted. After auditing ownership and dependencies, decide whether to add a root Unlicense plus exceptions/third-party notices, use a broader GPL-compatible project license for combined imported code, or retain finer-grained per-component licensing. The goal is the least restrictive **lawful** path consistent with the owner's intent.

## Fast reuse without avoidable licensing churn

Apply the [active reuse-first policy](ACCELERATED-DEVELOPMENT.md#reuse-first-implementation). Compatible maintained libraries and bounded permissively licensed source imports/ports are ordinary implementation choices; there is no preference for writing new code solely to avoid attribution. Use version-specific vendor specifications and existing clients (including Flood, Transdroid, Electorrent) to solve protocol and error-handling problems. Adopt actual compatible implementations where practical; do not bring in an entire Node/Python/legacy Android stack solely for a small mechanism.

For included source/dependencies, record the exact upstream URL, commit/version and applicable file-level terms, copyright/NOTICE, modification marking, relevant dependency/security and build compatibility, and where the required notices/source will be available. Preserve those notices with the change and use existing provenance records; a brief PR reference is sufficient for the decision, not a new approval or documentation campaign. Porting/adapting copyrighted source also requires permission; use documented interfaces and independently implemented behavior where copying is not authorized. For reference-only upstream behavior, cite the source but don't record it as shipped code.

The [December 23 owner decision](DECISIONS.md#d-v1-conditional-scope-and-trust-20261223) authorizes GPL-compatible direct reuse where it materially accelerates development, including compatible combined-work terms where necessary for lawful free distribution. Check exact terms, provenance, compatibility and combined distribution obligations first; preserve required notices/source and contributor rights. Final root/per-component license selection stays with the actual provenance audit; escalate concrete incompatible or unresolvable obligations, not ordinary compatible adoption already authorized. Do not import incompatible or unlicensed code while awaiting that decision, and continue independent work rather than blocking development on global relicensing. Do not assume that private development, later free distribution or attribution makes any code automatically compatible. The consolidated full-inventory/packaged credits and corresponding-source audit stays in the existing release task, with obligations preserved at inclusion.

## Attribution and provenance inventory (required before release)

Maintain one machine-readable manifest plus a human-readable Credits / Third-party licenses screen or packaged document. Record:

| Field | Required information |
| --- | --- |
| Component | project, dependency, file(s), version or source commit, repository URL |
| Origin | actual author/copyright holder where known; original license/SPDX and license file |
| Inclusion | direct copy, modified copy, runtime dependency, linked library, generated/bundled asset, reference-only research |
| Obligations | attribution, keep notice, modification marking, corresponding source, redistribution/license compatibility, patent/trademark boundaries |
| Delivery | where the license/NOTICE/credit is available in repository and distributed APK; source-link or archive when required |
| Verification | audit date, responsible reviewer, unresolved exceptions, automated license/SBOM result |

Reference-only inspiration and official protocol specifications should be credited in technical docs without incorrectly labeling them included source-code dependencies. Chunks-original elements can be released without demanding personal attribution, but preserve real third-party notices.

### Optional UnRAR decoding worker

The decoder source is pinned to [UnRAR 7.3.2 at `cacdcb8`](https://github.com/pmachapman/unrar/tree/cacdcb8cbe1813b6151e3f92f2ccec7afe4d6a41). Alexander Roshal’s [portable UnRAR terms](https://github.com/pmachapman/unrar/blob/cacdcb8cbe1813b6151e3f92f2ccec7afe4d6a41/license.txt) permit archive handling and packaging the utility with other software, and restrict reuse for developing a RAR-compatible archiver or recreating its compression algorithm. Chunks uses the source for decoding only. The build inserts the pinned license paragraph into the patched `file.cpp`, replaces the selected pathname open with the pre-open descriptor boundary, and puts the full pinned notice into the APK alongside the two supported native ABIs. Test probe libraries stay in disposable test packages. The unsigned release qualification route checks APK packaging and the exact JNI method under R8. Broader source/binary provenance, owner distribution choices and signed release acceptance remain in #10.

## Contributor and release policy

1. Contributors must have the right to submit their changes and knowingly agree to the applicable permissive/public-domain or project component license. Do not assume contributors waive their own rights merely because the owner wishes to. Keep accurate Git history and any legally mandated notices. No compulsory copyright transfer to the owner.
2. On each new direct dependency or copied asset, record the exact license and source and review compatibility with the intended release. Fail the release audit when a material inclusion has unknown legal provenance or irreconcilable terms; do not mark harmless architectural references as copied code.
3. Before shipping an APK or source release, inventory Gradle/Maven, native libraries, assets, source inclusions and generated distributions. Preserve installable license/notice access, exact source references and GPL corresponding-source duties where applicable. Separate mandatory notices from optional acknowledgements.
4. No ads, donation demand, paid tiers, authorship gate or restrictive commercial-rights claim is implied by this policy. Other authors retain whatever rights their license grants; users' freedom to copy/reuse follows the actual licenses, not a contradictory marketing slogan.
5. If legal provenance is ambiguous, annotate the precise blocker and continue with independent implementation. Do not delay rTorrent reliability, universal UX or normal non-distribution CI on speculative global license rewrites.

## Status and follow-through

**Approved intent:** unrestricted *eligible original work*, gratis distribution and accurate upstream attribution. **Not yet completed:** comprehensive provenance audit, explicit root and per-component licensing, credits/NOTICE in binaries, actual GPL-compatible direct-code provenance/obligations where adopted and final release compliance. These are governance/packaging tasks to be coordinated with existing [#10](https://github.com/gamesbyian/Chunks/issues/10) release work, not a new P0 app-development campaign.

Related: [remote adapter contract](REMOTE-BACKEND-ADAPTERS.md), [Android TV/backend roadmap](ANDROID-TV-AND-REMOTE-BACKENDS.md), [release build](BUILD.md), [documentation standard](DOCUMENTATION-STANDARD.md), [reuse audit](research/OPEN-SOURCE-REUSE-2026-10-29.md), [decision ledger](DECISIONS.md).
