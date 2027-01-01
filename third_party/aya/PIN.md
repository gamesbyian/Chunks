# AYA, pinned source

`src/main` is `aya/src/main` of [gamesbyian/AYA](https://github.com/gamesbyian/AYA), unmodified, released under the [Unlicense](UNLICENSE).

- Revision: `614b8fbb911a9198aa268604d937c2dfe6aa6eb0`, AYA's main branch after [AYA #178](https://github.com/gamesbyian/AYA/pull/178) was merged
- Git tree of `aya/src/main`: `b482a1709462e425ba07c3fb1b16648e98c09e10`
- When pinned, 2026-12-31: all 20 checks of the #178 head `f15f4669161a7e9f96e536f5777e455c438eb5cb` had passed, and the merged tree is identical to that head.

`python3 tools/check_aya_pin.py` fails when a file here differs from that tree. To move the pin, copy the directory again from a qualified revision and change both hashes. Do not edit the copy: a change that every app needs belongs in AYA, and one that only Chunks needs belongs in `app`.

`build.gradle.kts` is Chunks' own, because AYA builds with an older Android Gradle Plugin.
