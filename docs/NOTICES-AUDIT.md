# I9 — License/NOTICE audit: APK and CLI zip

Scope: `/home/szszszs/flit` build files plus the artifacts already on disk (built
2026-11-28, version 0.3.1). No Gradle, git, or edits outside this file. Source
files are owned by other agents in this wave; line numbers below are from the
current tree and should be re-verified before an integrator applies a fix.

Artifacts inspected:

| Artifact | Path | Notable content |
|---|---|---|
| Release APK | `app/build/outputs/apk/release/app-release.apk` | 550 entries; 0 `NOTICE*`, 0 `META-INF/DEPENDENCIES`, 0 GPL text |
| CLI zip | `harness/build/distributions/flit-cli-0.3.1.zip` | `THIRD-PARTY-NOTICES.txt` + `lib/*.jar` only; no `LICENSE` |
| Generated notices | `harness/build/generated/notices/THIRD-PARTY-NOTICES.txt` | 47 module rows; 42 carry the no-text marker |
| Installed notices | `harness/build/install/flit-cli/THIRD-PARTY-NOTICES.txt` | byte-identical to the generated file |
| Project license | `LICENSE` | full GPL-3.0 text, 693 lines |

## Findings

| ID | Severity | Finding | Evidence (file:line / artifact) | Concrete fix |
|---|---|---|---|---|
| P0-1 | P0 | The project's own GPL-3.0 text is absent from both distributed artifacts. It exists only in the source repo, while all public claims say the distributed program is GPL-3.0-or-later. | `LICENSE:1-17` declares GPL-3.0-or-later (full text through `:693`); `README.md:273-276`; `metadata/app.flit.share.yml:9`; `docs/OPERATIONS.md:1108-1111`. APK: `unzip -p …/app-release.apk` over all 550 entries finds no `GNU GENERAL PUBLIC LICENSE`. CLI zip: only `THIRD-PARTY-NOTICES.txt` and `lib/*.jar`; no `LICENSE` entry. `app/build.gradle.kts:65-84` has no asset/license inclusion; `harness/build.gradle.kts:96-101` adds only the notices file. | Copy the root `LICENSE` into the APK as `src/main/assets/licenses/LICENSE-GPL-3.0.txt` (integrator-owned Gradle/source edit), and add `from(rootProject.file("LICENSE")) { into("licenses") }` inside `distributions { main { contents { … } } }` at `harness/build.gradle.kts:96-101`. Verify both artifacts contain the full text before tagging. |
| P0-2 | P0 | CLI notices rows with no text: 42 of 47 module rows are only `(no license text in jar; see upstream artifact metadata)`. All Apache-2.0 dependencies (Ktor, Netty, Kotlin/kotlinx, ZXing, typesafe config, jansi, jetty ALPN, annotations) are in that set; only three BouncyCastle rows and two SLF4J rows carry MIT text. The marker is generated deliberately. | `harness/build.gradle.kts:50-54` searches only nine `META-INF` paths; `:85` writes the no-text marker; `:56-88` is the whole generator. Output: `…/THIRD-PARTY-NOTICES.txt:5` (ZXing), `:11` and `:14` (own modules), `:17` onward (Ktor/Netty/Kotlin). Sample rows with text: `bcpkix-jdk18on:1.87`, `bcprov-jdk18on:1.87`, `bcutil-jdk18on:1.87`, `slf4j-api:2.0.17`, `slf4j-simple:2.0.17`. | Extend the generator at `harness/build.gradle.kts:56-88` with a checked-in `group:name → SPDX id + license text` map (or resolve POM license URLs and cache the texts at build time). Fail the task when a resolved module has neither a jar entry nor a mapped text; emit the text, not the marker. Re-run `:harness:installDist` and `:harness:distZip` so both artifacts pick up the rewrite. |
| P1-1 | P1 | Dependency-attribution paths are explicitly excluded from the APK. `META-INF/DEPENDENCIES` is dropped even though the adjacent comment calls it a dependency-attribution listing; the APK therefore ships no dependency manifest at all. | `app/build.gradle.kts:59-61` (comment), `:67-71` (`excludes += setOf("META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties", "META-INF/DEPENDENCIES")`). APK: `unzip -Z1 …/app-release.apk | grep -ci dependenc` = 0. | Remove `"META-INF/DEPENDENCIES"` from the exclude set at `app/build.gradle.kts:70`, or replace the listing with a curated `assets/licenses/THIRD-PARTY-NOTICES.txt` generated from the same inventory as P0-2. Keep `INDEX.LIST` and `io.netty.versions.properties` excluded only if their contents are reproduced elsewhere. |
| P1-2 | P1 | `pickFirsts` collapse upstream license files at shared root paths, so the two surviving root texts are MIT texts from unrelated dependencies, not an attribution set. Apache-2.0 coverage in the APK comes only from five nested AndroidX license files; the other Apache-2.0 dependencies ship no license text. | `app/build.gradle.kts:72-82` picks first for `META-INF/LICENSE`, `LICENSE.txt`, `LICENSE.md`, `LICENSE-notice.md`, `NOTICE`, `NOTICE.txt`, `NOTICE.md`, `AL2.0`, `LGPL2.1`. APK root: `META-INF/LICENSE.txt` (1178 B) is QOS.ch/SLF4J MIT; `META-INF/LICENSE.md` (1171 B) is BouncyCastle MIT. Apache-2.0 text appears only at `META-INF/androidx/annotation/annotation/LICENSE.txt`, `META-INF/androidx/collection/collection{,-ktx}/LICENSE.txt`, `META-INF/androidx/lifecycle/lifecycle-common{-java8}/LICENSE.txt` (10175 B each). The remaining 76 `META-INF/*.version` entries are version strings only. Dependency declarations: `app/build.gradle.kts:103-121`, `protocol/build.gradle.kts:11-20`, `core/build.gradle.kts:11-12`. | Do not treat `pickFirsts` as the attribution mechanism. Ship one curated notices asset in the APK (same generated text as the CLI, with real license bodies), as proposed in P0-1/P1-1. Keep the jar-level `pickFirsts` solely to make packaging deterministic. |
| P1-3 | P1 | No `NOTICE` entry ships in either artifact, although both build files configure NOTICE paths. The CLI generator scans NOTICE paths and finds none, so it emits no NOTICE section; the APK keeps NOTICE paths via `pickFirst` but has zero NOTICE files. | `harness/build.gradle.kts:52-53` lists `META-INF/NOTICE`, `NOTICE.txt`, `NOTICE.md`; `app/build.gradle.kts:77-79` pickFirsts the same paths. Inspection: 0 NOTICE entries in the 550-entry APK, 0 in the CLI zip, 0 in any `harness/build/install/flit-cli/lib/*.jar`. | Add a NOTICE section to the generated file even when empty, and widen `licensePaths` at `harness/build.gradle.kts:50-54` to include `META-INF/LICENSE-2.0.txt`, `META-INF/LICENSE-*`, and root `NOTICE*`/`LICENSE*` variants. If a dependency is known to require a NOTICE, add its text to the checked-in map from P0-2 rather than relying on jar entries. |
| P1-4 | P1 | The project's own modules appear in the CLI notices as third-party rows with no text and an `unspecified` version, so the bundle mislabels GPL-covered code. | `…/THIRD-PARTY-NOTICES.txt:10-11` (`flit:core:unspecified` + no-text marker), `:13-14` (`flit:protocol:unspecified` + marker). Version source: `harness/build.gradle.kts:34-35` sets `version = "0.3.1"` only for the application; project dependencies carry no version. | In the generator at `harness/build.gradle.kts:61-65`, special-case artifacts whose `moduleVersion.id.group == "flit"` (or whose file is a project jar): label them `flit:<name> (<project.version>)`, state `GPL-3.0-or-later`, and append the root `LICENSE` text once at the top of the file rather than per row. |

## What actually ships, by license family

| License / text | APK | CLI zip | Declarations |
|---|---|---|---|
| GPL-3.0-or-later (project Flit) | No text in any entry | No `LICENSE` file; own modules are no-text rows | `LICENSE:1-17`, `README.md:273-276`, `metadata/app.flit.share.yml:9` |
| MIT (BouncyCastle 1.87, SLF4J 2.0.17) | Yes — root `META-INF/LICENSE.md` (BC) and `META-INF/LICENSE.txt` (SLF4J) | Yes — 5 rows with text | `gradle/libs.versions.toml:8,11,33-35`, `app/build.gradle.kts:103-121`, `protocol/build.gradle.kts:19-20`, `harness/build.gradle.kts:15` |
| Apache-2.0 (AndroidX/Compose/CameraX, Kotlin, kotlinx, Ktor, Netty, ZXing) | Partial — 5 nested AndroidX `LICENSE.txt` files only; no text for Kotlin/Ktor/Netty/ZXing/Compose/CameraX | No — every such row has the no-text marker | `gradle/libs.versions.toml:2-6,12-16,21-32,36-40`, `app/build.gradle.kts:104-118`, `protocol/build.gradle.kts:11-17`, `harness/build.gradle.kts:13-17` |
| Dependency-attribution listing (`META-INF/DEPENDENCIES`) | Excluded (`app/build.gradle.kts:70`); 0 entries | Not generated | — |
| NOTICE text | 0 entries despite `pickFirsts` | 0 entries despite `licensePaths` | `app/build.gradle.kts:77-79`, `harness/build.gradle.kts:52-53` |

## Ordered fix list

1. Add the root GPL text to both artifacts (P0-1): APK asset under `app/src/main/assets/licenses/`; `LICENSE` copied into the CLI distribution contents at `harness/build.gradle.kts:96-101`.
2. Replace the CLI generator's no-text marker with real license bodies via a checked-in `group:name → SPDX + text` map, and make missing text a build failure (P0-2, P1-3).
3. Special-case `flit:*` rows: correct version label, GPL id, and one embedded project license (P1-4).
4. Restore or replace `META-INF/DEPENDENCIES` in the APK (P1-1); keep `pickFirsts` for determinism only, and add a curated notices asset for attribution (P1-2).
5. Add artifact assertions to CI (integrator-owned, `.github/workflows/rig.yml`): fail if the APK lacks the GPL text or a notices asset, if the CLI zip lacks `LICENSE`, or if `grep -c 'no license text' THIRD-PARTY-NOTICES.txt` is non-zero. Run these only on freshly built artifacts.

All five fixes require edits outside this file; none were made here.
