# cumba-oss-corej-rest

The **Spring Boot REST API** over the
[coreJ](https://github.com/cumba-oss/cumba-oss-corej) CDISC conformance engine: create a session,
upload study files, start a check run, poll its status, and page through the findings. An OpenAPI
document and Swagger UI are generated from the controllers.

Part of the [cumba-oss](https://github.com/cumba-oss) set. The engine itself lives in
[cumba-oss-corej](https://github.com/cumba-oss/cumba-oss-corej), the rule corpus in
[cumba-oss-corej-rules](https://github.com/cumba-oss/cumba-oss-corej-rules), the SPA that talks to
this API in [cumba-oss-corej-web](https://github.com/cumba-oss/cumba-oss-corej-web), and the
command-line client over the same engine in
[cumba-oss-corej-cli](https://github.com/cumba-oss/cumba-oss-corej-cli).

This repository is a **single Maven module** — the root pom *is* the artifact
(`net.cumba:cumba-oss-corej-rest`, `packaging=jar`). There is no `clients/` directory and no
`dist/` module.

## ⛔ Nothing here is published to Maven Central

This is an **application, not a library** — there is no coordinate to depend on. The artifact is
excluded from Central via `excludeArtifacts` in the pom's `deploy-central` profile.

⚠ That exclusion is **plugin configuration, deliberately not a property**: a property is a Maven
*user* property, which a release job's `-D` silently overrides per module. That precedence is
exactly how `net.cumba:coverage:0.0.4` became public and immutable.

The libraries this service consumes *are* on Central, released separately on their own cadence:

| Library | Version pinned by |
|---|---|
| `cumba-oss-commons` | `dependency.cumba-oss-commons.version` |
| `cumba-oss-datatable` | `dependency.cumba-oss-datatable.version` |
| `cumba-oss-corej` | `dependency.cumba-oss-corej.version` |

(properties in `pom.xml`; on `main` each names the sibling's current `-SNAPSHOT`, on a tag a
release). The web stack is Spring Boot `4.1.1` plus springdoc `3.1.1`.

## Releases

Tagging `vX.Y.Z` builds, signs and attaches **four** files to the release, on both the GitHub and
the Gitea mirror:

```
cumba-oss-corej-rest-<version>.zip        ← the runnable distribution
cumba-oss-corej-rest-<version>.zip.asc
cumba-oss-corej-rest-<version>.jar        ← the plain artifact, also on Nexus
cumba-oss-corej-rest-<version>.jar.asc
```

⭐ **The zip is what you run** (§ Running). The jar is kept for consumers who assemble their own
classpath; on its own it is not runnable.

The two releases are cut independently from the same tag by `.github/workflows/ci.yml` and
`.gitea/workflows/main.yml`; the Gitea run additionally deploys to the internal Nexus. Nothing
reaches Maven Central.

⚠ `GPG_PRIVATE_KEY` and `GPG_PASSPHRASE` are **organisation-level** secrets on `cumba-oss`, so
they are inherited here rather than set per repository. The signing path has run for every tag cut
so far: each GitHub release carries a `.asc` beside its zip and its jar. The release job fails by
name on an empty key rather than publishing unsigned assets.

### Verifying a release asset

**Every asset is signed** — the zip as well as the jar — with the same GPG key as the project's
Maven Central artifacts, one trust root rather than two. Nothing here reaches Central, so the
release asset is the **only** delivery, and a release asset **can be replaced in place** by anyone
with write access: unlike an immutable Central artifact, the signature is the only thing standing
between you and a swapped file.

⚠ Verify the asset you actually intend to run. For most people that is the **zip**:

```bash
curl -sLO <asset-url> && curl -sLO <asset-url>.asc
gpg --verify cumba-oss-corej-rest-<version>.zip.asc cumba-oss-corej-rest-<version>.zip
# and the same two lines with .jar, if you are consuming the jar
```

Key fingerprint: `AE5AA7685BED3FC5DF4AE8DD7727EF25F931AF6B`

⚠ **Release assets are mutable**, unlike Central artifacts. The signature proves an asset is
authentic; **your pinned hash proves *which* authentic asset you adopted.** Record both, and
don't assume re-downloading a tag returns the same bytes.

## Build

Java 25, Maven 3.10.0+.

```bash
mvn -B clean install -Drevision=0.4.0-SNAPSHOT
```

The pom's `<revision>` (`0.4.0-SNAPSHOT` at the time of writing) is also its fallback value, so
`-Drevision=…` may be omitted locally; CI always passes it explicitly.

### ⚠ A plain `mvn verify` is not the CI gate

Three of the four gate flags default to **permissive** so that day-to-day builds are not blocked
by a style finding, and `spotless` in its default mode *reformats your sources* instead of
failing on them:

| Property | Default here | CI |
|---|---|---|
| `maven.compiler.failOnWarning` | `true` | `true` |
| `pmd.failOnViolation` | `false` | `true` |
| `spotbugs.failOnError` | `false` | `true` |
| `spotless.check` | `false` (applies) | `true` (checks) |

To run what CI runs — the `MAVEN_CI_GATES` value from both workflow files:

```bash
mvn -B spotless:check -Drevision=0.4.0-SNAPSHOT
mvn -B clean install -Drevision=0.4.0-SNAPSHOT \
    -Dmaven.compiler.failOnWarning=true -Dspotless.check=true \
    -Dpmd.failOnViolation=true -Dspotbugs.failOnError=true
```

CI then runs — on Gitea only — Sonar, the Nexus deploy and the release on top. The Pitest
mutation pass (`-P Pitest`) runs in no CI; it is a manual run.

## Building `main`

On `main` the version is a `-SNAPSHOT`, and so is every sibling `cumba-oss-*`
artifact it depends on. Each sibling publishes its snapshot to the Central
Portal snapshot repository on every push to its `main`. The poms deliberately
name no snapshot repository, so a clone that has not built the siblings itself
needs a settings file that adds it (the same one CI writes):

```xml
<settings xmlns="http://maven.apache.org/SETTINGS/1.2.0"
          xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
          xsi:schemaLocation="http://maven.apache.org/SETTINGS/1.2.0 https://maven.apache.org/xsd/settings-1.2.0.xsd">
  <profiles>
    <profile>
      <id>central-portal-snapshots</id>
      <repositories>
        <repository>
          <id>central-portal-snapshots</id>
          <url>https://central.sonatype.com/repository/maven-snapshots/</url>
          <releases><enabled>false</enabled></releases>
          <snapshots><enabled>true</enabled></snapshots>
        </repository>
      </repositories>
    </profile>
  </profiles>
  <activeProfiles>
    <activeProfile>central-portal-snapshots</activeProfile>
  </activeProfiles>
</settings>
```

```bash
mvn -gs central-snapshots.xml clean install
```

`-gs` replaces only the Maven installation's global settings; your
`~/.m2/settings.xml` still applies. Alternatively install the siblings locally,
in order: commons → formats → datatable → swingx-msp → corej. A release build
(a tag) never needs this: it depends on released versions from Maven Central
only. Central deletes snapshots after 90 days.

## Running

The Spring Boot entry point is `net.cumba.corej.rest.CorejRestApplication`. It serves on port
`8080` by default (`server.port` in `src/main/resources/application.yaml`).

### From a release — the distribution zip

Every release carries **`cumba-oss-corej-rest-<version>.zip`**, a self-contained runnable
bundle. Download it (and its `.asc`, see *Verifying a release asset*), unzip, run:

```bash
unzip cumba-oss-corej-rest-<version>.zip
cd cumba-oss-corej-rest-<version>
JAVA_OPTS=-Xmx8g ./run.sh          # run.bat on Windows
```

```
cumba-oss-corej-rest-<version>/
├── cumba-oss-corej-rest.jar     the cumba-oss-bootstrap launcher
├── cumba-oss-corej-rest.conf    launcher + JVM configuration
├── run.sh   run.bat
├── config/application.yaml      external Spring configuration (overrides)
├── rules/  rules-define/          the pinned corpus, shipped populated
├── dictionaries/                ships empty; all three have a README
└── lib/                         the application jar and every dependency
```

The bundle is **relocatable** — put it anywhere and start `run.sh` by any path, from any working
directory. `JAVA_OPTS` goes to the JVM; arguments go to Spring Boot
(`./run.sh --server.port=9090`).

`cumba-oss-corej-rest.jar` is not the application: it is
[`cumba-oss-bootstrap`](https://github.com/cumba-oss/cumba-oss-commons), a dependency-free
launcher that reads the sidecar `.conf` beside it, applies its `[properties]` as system
properties, assembles the `lib/` classpath and invokes `CorejRestApplication`. ⚠ **The jar and
the `.conf` must keep the same basename** — the lookup is "strip `.jar`, append `.conf`, look
beside me". Rename one, rename both, or pass `-Dbootstrap.config=<path>`.

There are **two configuration files, and they are not interchangeable**:

| File | Read by | Holds |
|---|---|---|
| `cumba-oss-corej-rest.conf` | the launcher | the classpath, JVM system properties, and the engine's `corej.rules.dir` / `corej.define.rules.dir` / `corej.dictionariesDir` |
| `config/application.yaml` | Spring | `server.port`, `corej.*` yaml keys, springdoc, multipart limits — overriding the copy packaged in the jar |

⛔ Putting `corej.rules.dir` in `config/application.yaml` binds **nothing** and fails silently
(see below). It belongs in the `.conf`, where the bundle already sets it.

### From a checkout

```bash
mvn -B org.springframework.boot:spring-boot-maven-plugin:4.1.1:run
```

⚠ Use the **fully-qualified** coordinate. The short `mvn spring-boot:run` does *not* work here:
the plugin is declared only inside the `generate-openapi` profile, so prefix resolution fails with
`No plugin found for prefix 'spring-boot' in the current project` (measured). `4.1.1` is the
`dependency.spring-boot.version` pinned in the pom.

`mvn package` also builds the distribution zip at `target/cumba-oss-corej-rest-<version>.zip`,
and the same tree exploded at
`target/cumba-oss-corej-rest-<version>/cumba-oss-corej-rest-<version>/` for `src/test/smoke.sh`.

⚠ **Two levels, not one.** The assembly's `dir` format nests its `<baseDirectory>` inside the
execution's `<finalName>`, so the bundle root is the doubled path above — pointing the smoke
script at the outer directory reports `bundle is missing run.sh` on a perfectly good build.

⚠ **The plain jar is still not runnable, by design.** `spring-boot:repackage` is deliberately
not bound: `target/cumba-oss-corej-rest-<version>.jar` carries no `Main-Class` and no
dependencies, and `java -jar` on it fails. It remains the artifact published to Nexus and is
still attached to the release for consumers who manage their own classpath — the **zip** is what
you run.

### API surface

Swagger UI at `/swagger-ui.html`, the OpenAPI document at `/v3/api-docs`.

| Path | Verbs | What |
|---|---|---|
| `/api/info` | GET | service name, build version and `capabilities` (the run-request keys it reads) |
| `/api/meta/run-options`, `/api/meta/rules` | GET | valid values for the run form, derived from the rules directory |
| `/api/sessions` | GET, POST | list / create a session |
| `/api/sessions/{id}` | PATCH, DELETE | rename, delete |
| `/api/sessions/{id}/files` | POST, DELETE | upload (multipart), clear |
| `/api/sessions/{id}/files/from-url` | POST | fetch a file by URL server-side |
| `/api/sessions/{id}/files/{filename}` | DELETE | delete one file |
| `/api/sessions/{id}/files/{filename}/define-version` | GET | detected Define-XML version |
| `/api/sessions/{id}/checks` | POST | start a check run |
| `/api/checks` | GET | list runs |
| `/api/checks/{id}` | DELETE | delete a run |
| `/api/checks/{id}/status`, `/cancel` | GET, POST | poll, cancel |
| `/api/checks/{id}/findings` | GET | paged findings |
| `/api/checks/{id}/dataset-groups`, `/conformance`, `/rules`, `/artifacts` | GET | report projections |
| `/api/checks/{id}/report`, `/report-v2` | GET | the stored report verbatim (JSON, or XLSX by `Accept`) |
| `/api/checks/{id}/log`, `/log/file`, `/log/lines` | GET | run log |
| `/api/checks/{id}/rules/{coreId}/definition` | GET | one rule's definition |

Responses over 4 KB are gzipped (`server.compression`) — validation reports are large JSON, and a
big v1/v2 report can exceed 70 MiB. Multipart limits are lifted to 512 MB per file and per
request; tune both per deployment.

To dump the OpenAPI document to `target/openapi.json` (starts the app, dumps, stops it):

```bash
mvn -B -Pgenerate-openapi verify -Drevision=0.4.0-SNAPSHOT
```

⚠ Neither plugin in that profile is version-pinned, so the dump resolves whatever plugin release
Maven finds newest. It is opt-in and out of the CI gate, so this has not bitten yet — but it is
not reproducible.

## Configuration

Service settings live under the `corej:` key in `src/main/resources/application.yaml`:

| Key | Default | What |
|---|---|---|
| `corej.sessions.dir` | unset → fresh OS temp dir, removed on shutdown | per-session upload staging |
| `corej.reports.dir` | unset → fresh OS temp dir, removed on shutdown | per-run report JSON (the source of truth for every report endpoint) |
| `corej.reports.cache.ttl` / `.max-entries` | `30m` / `64` | in-memory cache of parsed reports |
| `corej.persistence.rehydrate-on-startup` | `true` | rebuild sessions and runs from their on-disk manifests at startup |
| `corej.runs.max-parallel` | `2` | concurrently executing check runs across all sessions; the rest queue as `PENDING` |
| `corej.engine.max-errors-per-rule` | unset | service-wide default per-rule findings cap |
| `corej.cache-seed.*` | `enabled: false` | opt-in, startup-only seeding of the unified CDISC metadata store — from the Python engine's pickles for deployments with no API key, or from the live CDISC Library with `from-api: true` |
| `corej.cache-seed.target-store` | unset → `CDISC_METADATA_STORE` / `cdisc.metadata.store`, else `~/.cumbaDataBrowser/metadata-cache.zip` | the store file to seed — **and the store every validation run reads**, outranking an ambient `CDISC_METADATA_STORE`, so seeding and validating cannot drift apart. Applies even with `enabled: false`, for a deployment that provisions the store out of band and only points at it |

Set `sessions.dir` and `reports.dir` to distinct **persistent** directories to survive a restart;
a temp dir is always fresh, so `rehydrate-on-startup` has no effect there.

Spring's relaxed binding gives every key an environment-variable spelling: uppercase, `.` → `_`,
and **hyphens removed** — `corej.sessions.dir` is `COREJ_SESSIONS_DIR`, but
`corej.runs.max-parallel` is `COREJ_RUNS_MAXPARALLEL`, not `COREJ_RUNS_MAX_PARALLEL`.

`spring.application.name` is `corej-cdisc-rest` and the config prefix is `corej:`. Both are
**deliberately not renamed** — they are wire- and ops-visible identifiers, not namespace tokens.

## A start-up seed that drops products

A start-up seed never writes the store in place: it seeds a copy beside it and publishes that copy
only when it yielded metadata — a seed that yields nothing (a wrong folder, tag or key) leaves the
store as it was, with a WARN. A seed that drops products the store held (the source no longer
offers them, `corej.cache-seed.refresh=true` ignores the store's own, or a CDISC Library fetch
failed) **is published**, with a WARN naming the products the new store no longer holds; they are
not re-acquired at the next start, so restart with `corej.cache-seed.refresh=true` once the source
offers them. The one exception is the automatic re-seed on the first start after an upgrade that
changed the errata register: when its loss comes with seed warnings (a failed fetch among them),
the store is kept on its old register and the next start retries. Unlike the CLI and the data
browser, a start-up seed does not check whether another program published the store while it ran.

## An explicit CT selection (`ctPackages`)

(PLAN-feature-rest-report-surface RS1.) A run request may name its controlled terminology in
`ctPackages` — package ids such as `sdtmct-2024-03-29`, in order, the CLI's `-ct`. A non-empty list
is what the run uses: the define's `def:Standards` and the Trial Summary are then out of play. Empty
or absent keeps that default. `GET /api/meta/run-options` lists in `ctPackages` the packages the
store the runs read holds, sorted. The request check is **stricter than the CLI's**: a blank id or
an id named twice is a 400, and with a store configured every id must be held by it — whatever its
standard, an `adamct-…` id on an SDTM run included — else a 400 naming the id and why (not a valid
id, no CDISC CT release of that date, or not held: re-seed). Without a store, or with one that does
not open, nothing is pre-checked: the run degrades as it would without the list (CT rules SKIP).
`GET /api/info` states the `ctPackages` capability, so the CLI's `--remote -ct` forwards the list
only to a server that reads it.


## The web SPA at an origin of its own (`corej.cors.allowed-origins`)

(PLAN-feature-rest-report-surface RS4.) By default the web SPA reaches this service on its own
origin — nginx proxies `/api`, or the SPA is bundled into the jar — and no CORS is involved. For a
split deployment (the SPA at `https://corej.example.com` calling this service at
`https://corej-api.example.com` directly, the SPA image's `API_BASE_URL`), list the SPA's origin in
`corej.cors.allowed-origins` (`COREJ_CORS_ALLOWEDORIGINS`, comma-separated): exact origins,
`scheme://host[:port]` with `http` or `https`, never a pattern or `*` — start-up refuses such an
entry, and one with a path, a query, a fragment or user information, which no browser `Origin`
could ever equal. Cross-origin calls to `/api/**` are then allowed with GET, POST, PATCH and DELETE
and the headers `Content-Type` and `Accept`, without credentials (the service has no cookie and no
session); an error answer (a 404 problem, an upload over the size cap) carries the CORS headers
too. An empty list — the default — registers no CORS handling at all.

⚠ **Every browser origin that reaches this service through a proxy must be listed — the API's own
public origin included if Swagger UI is used.** With a non-empty list the CORS check covers all of
`/api/**`, and this service trusts no forwarded header (no `server.forward-headers-strategy`, on
purpose: trusting `X-Forwarded-*` needs a trusted-proxy list). Behind a TLS proxy it therefore
compares a request's `Origin` with the proxy's inner `scheme://host`, and every browser origin is
foreign to it. A same-origin GET carries no `Origin` and passes, but a POST, PATCH or DELETE does
carry one, and from an unlisted origin it is refused `403 Invalid CORS request`: the SPA container's
`/api` fallback (it sends the SPA's origin), Swagger UI on the API's own public origin
(`https://corej-api.example.com`), a second web container proxying `/api`. List each, e.g.
`COREJ_CORS_ALLOWEDORIGINS=https://corej.example.com,https://corej-api.example.com`.


## The metadata store's codetables

The CDISC codetable rules read the store's codetables part, seeded from the codetable mapping files
you download from CDISC (`<ID>_Codetable_Mapping_<yyyy-MM-dd>.xlsx`): set
`corej.cache-seed.codetables-dir` to their folder (see `application.yaml`). ⚠ The folder is read
only by the start-up seed, which runs only with `corej.cache-seed.enabled=true` (default `false`),
and into an existing store only with `corej.cache-seed.refresh=true`: adding or changing the folder
— or the files in it — needs one start-up with both. With seeding enabled and refresh off, start-up
WARNs (and says the folder is not read on this start) when the store's codetables are not seeded or
outdated, or when the folder's recognised files differ from the ones the store was seeded from. The
store records those files by name and SHA-256, not the folder path, so the same path with added,
removed or replaced files is noticed too. Codetables a NEWER build wrote (a higher reader revision)
read as not seeded here; start-up then WARNs that they come from that newer build and gives no
refresh advice, since a refresh would replace them. With seeding disabled nothing at start-up reads the
folder, and `GET /api/meta/store-status` names `corej.cache-seed.enabled=true` in its remedy. Keep earlier codetable editions in the folder: only editions dated on or before the
bound CT apply.

`GET /api/meta/store-status` reports the part of the store the runs read: `codetables`
(`SEEDED`, `NOT_SEEDED`, `OUTDATED`, or `UNKNOWN` without a store — or when the configured store
file does not exist, which the `line` says), `editions`
(`<ID>@<yyyy-MM-dd>`), `readerRevision` and a `line` (`Codetables: seeded (…)` /
`… not seeded: re-seed …` / `… outdated: re-seed …`). A run's conformance block carries
`codetables` only when a codetable rule SKIPPED for that reason, and `hgncVersion` when the HGNC
dictionary was loaded.

## Third-party licences

The bundle ships `THIRD-PARTY.txt` and the licence texts. The third-party list is regenerated by
every build from the resolved dependencies' POMs (`license:add-third-party` with `force`). The texts
sit under `third-party/<groupId as a path>/<artifactId>/<version>/`: whatever NOTICE / LICENSE files a
jar's `META-INF` carries (every case spelling), and — for the jars that carry none — the licence
texts this repository keeps in `src/license/third-party/` (BSD, MIT, EPL/EDL …; its `SOURCES.txt`
names each text's origin), plus one copy of the Apache License 2.0 (`third-party/LICENSE-Apache-2.0.txt`)
for the Apache-licensed jars that ship no text. The `verify-third-party-staged` enforcer execution
asserts the exploded bundle: Apache POI's transitive set listed, POI's NOTICE and the Apache copy
staged, and a text for every listed artifact under a licence other than Apache's — a version bump
of such a jar turns the build red until its text is checked and moved to the new version's
directory.

## ⭐ The rule corpus is bundled

**`rules/` and `rules-define/` in the distribution bundle ship FULL**, so a freshly unzipped
service offers rule packages immediately. Until 2026-09-11 both shipped empty with a README
telling the operator to unzip a release asset in by hand — and until they did, the service
started normally, accepted every request and validated nothing, with `/api/meta/run-options`
offering an empty `packages` array.

`download-corej-rules` in `pom.xml` fetches two assets of one pinned
[cumba-oss-corej-rules](https://github.com/cumba-oss/cumba-oss-corej-rules) release at
`generate-resources` — `cumba-oss-corej-rules-<version>.zip` (data rule packages) and
`cumba-oss-corej-rules-define-<version>.zip` (Define-XML packages) — verifies each against its
own `sha256`, and `src/assembly/dist.xml` stages them into the bundle. The corpus is still not
a Maven dependency: the engine discovers packages through the directory's `packages.json`.

⚠⚠ **Bumping the corpus is a five-repo change** — this repo, `cumba-oss-corej-cli`, the two
internal twins and `cumba-databrowser` all pin `dependency.corej-rules.tag` and the two hashes.
Bump the tag, the version and **both** hashes together, and re-measure
`corej.rules.draft-packages`.

⚠ The build (and a `docker build`) therefore needs access to `github.com` the first time a pin
is used; afterwards `~/.m2/download-cache` serves it and `mvn -o` works.

### Engine and corpus compatibility

The engine and the corpus each carry a **rule-language level** — `RuleLanguage.LEVEL` in
`cumba-oss-corej-core`, `rules-src/LANGUAGE-LEVEL` in the corpus (equal on `main`); the corpus's
build fails when its level differs from the engine it is built against. ⚠ The engine does **not**
read the level at run time, so a corpus of another level is not refused when it loads — it is
simply unsupported. A release of this bundle pins the corpus release built against its engine
(`v0.3.0`: engine `0.6.0`, corpus `v0.5.0`); if you point the engine at another corpus, use one
built against the same engine version. The levels first ship with the next releases: engine 0.7.x
needs corpus 0.6.x or later.

### What is in the corpus

- **No CORE rule family.** Those rules are externally sourced and may not be redistributed as a
  set. Consequence: **the bundled corpus has no TIG coverage** — the only TIG package outside
  the CORE family is `rules-draft-tig-1-0`.
- **No DRAFT family.** The pinned `v0.5.0` ships 32 packages, none of them `rules-draft-*` —
  the parked candidate rules are generated and tested upstream but not released.

### The guards

`verify-corej-rules-staged` (antrun, `prepare-package`) counts what was unpacked and fails by
name: `packages.json` present in each corpus, ≥ 28 `rules-*.json`, ≥ 4 `rules-define-*.json`, and
**exactly** `corej.rules.draft-packages` DRAFT packages. `src/test/smoke.sh` then asserts the same
files in the **assembled** bundle and requires the **running** service's `/api/meta/run-options`
to offer a non-empty `packages` array.

The three are deliberately different subjects, because the fileSets that join them point
**through a version-bearing directory** (`cumba-oss-corej-rules-<version>/rules/`), and a wrong
path there stages nothing at all, silently, with every gate green. Measured: a bundle whose
`.conf` points away from its own staged corpus passes every file-level check and fails only the
service-level one.

⛔ **The rules directory is *not* a `corej:` yaml key.** It is resolved by the engine, not by
Spring, from `COREJ_RULES_DIR`, then the `corej.rules.dir` system property, then `./rules`.
Putting `corej.rules.dir` in `application.yaml` binds nothing and fails silently — the service
starts and `/api/meta/run-options` simply offers no rule packages.

⭐ **The distribution zip already handles this.** `cumba-oss-corej-rest.conf` sets each of the
three directories to `${env:COREJ_…:-${sys:<property>:-${bootstrap.dir}/<dir>}}`, giving

    COREJ_* environment  >  -D system property  >  the bundle's own directory

— the engine's documented precedence, but resolving against the bundle instead of the working
directory of whatever supervises the service. ⚠ The `${sys:…}` level is not cosmetic: the
launcher applies `[properties]` with an unconditional `System.setProperty`, so a two-level form
would *overwrite* a `-D` the operator passed. To run a **different** corpus version, point
`COREJ_RULES_DIR` elsewhere, or replace the contents of the bundle's `rules/` (contents, not the
archive's top-level directory) — see `rules/README.md` — and restart.

## Serving the SPA from this jar (`bundle-web`)

The SPA in [cumba-oss-corej-web](https://github.com/cumba-oss/cumba-oss-corej-web) is **not** in
this repository; it is released as its own signed archive. The opt-in `bundle-web` profile inlines
a built SPA into this jar's `static/`, so the API serves the UI at `/` on the same origin and no
CORS configuration is needed:

```bash
unzip cumba-oss-corej-web-<version>.zip -d ./web-dist
mvn -B -Pbundle-web clean package -Drevision=0.4.0-SNAPSHOT -Dweb.dist.dir=$PWD/web-dist
```

⚠ `web.dist.dir` is a **property with no usable default** rather than a relative path. In the
monorepo it pointed at a sibling `../corej-web/dist`, which does not resolve across the
repository split; the default now names a directory that does not exist, so a run that forgets
`-Dweb.dist.dir` is skipped with a warning and yields an API-only jar instead of copying
something arbitrary. The profile does not change the default build.

Bundled this way, the SPA's **brand** (its look — `brands/README.md` in the web repository) is
served as `/brand/` by `BrandResourceConfig`: `COREJ_BRAND_NAME=<name>` selects it (`neutral` by
default, `p300` ships with the SPA; ⚠ `COREJ_BRAND` is not the variable — it names the
`corej.brand` object, selects nothing, and the service refuses to start on it rather than silently
serving `neutral`), looked up under
`corej.brand.directory` first (`config/brands/` of the bundle, or `COREJ_BRAND_DIRECTORY`) and then
among the brands packaged with the SPA. An unknown or invalid name **fails start-up** naming the
available ones. An API-only jar serves no `/brand/`.

For the cross-origin alternative — a separately hosted SPA — list its origin in
`corej.cors.allowed-origins` instead of bundling ("The web SPA at an origin of its own" above).

## Containers

`Dockerfile`, `docker-compose.yml` and `docker-entrypoint.sh` build and run the service from this
repository alone:

```sh
docker compose up -d --build
docker compose logs -f                 # the startup notices are here
curl -fsS http://localhost:8080/api/info
```

The build stage runs one `mvn -B -DskipTests package` and unpacks the dist zip; the runtime stage
is a JRE over that bundle, running as uid 1000. Compose bind-mounts `./corej-data` at `/app/data`,
so sessions, reports, the rule corpora, the dictionary store and the unified CDISC metadata store
all stay on the host — `mkdir -p corej-data && sudo chown -R 1000:1000 corej-data` once, first.
Copy `.env.example` to `.env` to change any of it.

⭐ The image **does** ship both rule corpora, pinned and hash-verified at build time; the
entrypoint seeds them into `corej-data/rules` and `corej-data/rules-define` on first start. ⚠
Seeding is skipped once a directory holds its own `packages.json`, so a corpus you unpack there
wins and is never overwritten.

Three things the image deliberately does **not** carry, each announced once at startup rather than
discovered per run:

- **No SPA — the image is API-only.** `bundle-web` needs a pre-built SPA handed to it via
  `-Dweb.dist.dir`, and there is nothing here for a container build to inline. `/api` and
  `/swagger-ui.html` are what it serves.
- **No dictionary installer.** The installer is the CLI, a separate repository. Run the
  `cumba-oss-corej-cli` image against the same `./corej-data`, or mount a licensed distribution at
  `/licensed-dictionaries/<type>`.
- **No metadata store.** `CDISC_METADATA_STORE` is pointed at
  `/app/data/metadata-cache.zip` on the bind mount — the engine's own default
  `~/.cumbaDataBrowser/metadata-cache.zip` would be an image-layer path, because the runtime user's
  home is `/app` — but the file itself is never created: only its parent directory, because an
  empty file is a regular file the engine accepts as configured and then fails to open. Seed it
  once with `COREJ_CACHESEED_ENABLED=true`, or provision it out of band.
  ⚠ **Store format 5 (2026-10-03; errata register and text normalisation):** a store of an older
  format (4, 3, or 2 from an earlier release) is
  refused — every run on it fails and `/api/meta/run-options` answers **503** naming the remedy —
  until it is re-provisioned, or re-seeded at start-up with `COREJ_CACHESEED_ENABLED=true` (no
  `refresh` needed). A store written by a NEWER build is left alone (a downgrade); only
  `COREJ_CACHESEED_REFRESH=true` replaces it.
  ⚠ A `corej-data/api-cache` left over from an earlier deployment is the **retired** web-API cache;
  nothing reads it, and the container says so once at startup.

## Container image

CI publishes **`docker.io/p300/corej-rest`** to Docker Hub, for linux/amd64 and linux/arm64. The
`publish-image` job of `.github/workflows/ci.yml` builds [`Dockerfile.runtime`](Dockerfile.runtime)
from the release zip the build job produced — the zip's bundle (top-level directory stripped) under
a JRE — so the image carries the release's bytes and no Maven runs inside the image build.

| pushed by      | tags                                                                                             |
| -------------- | ------------------------------------------------------------------------------------------------ |
| a tag `vX.Y.Z` | `X.Y.Z` and `latest` — `latest` only ever means a release                                        |
| a push to main | `X.Y.Z-SNAPSHOT`, the pom's `<revision>` (moves with main), and `sha-<short commit>` (immutable) |

The self-building `Dockerfile` and `docker-compose.yml` above stay for local builds from the
sources; the two runtime stages are kept in step. The ready-to-run stacks of this image — alone,
and behind the validator SPA — are in the deploy repo
[`cumba-oss-corej-deploy`](https://github.com/cumba-oss/cumba-oss-corej-deploy) (`corej-rest/`,
`corej-web/`).

## What is deliberately not here

- **The web SPA.** See `bundle-web` above.
- **The rule editor.** It has repositories of its own:
  [`cumba-oss-corej-rule-editor-web`](https://github.com/cumba-oss/cumba-oss-corej-rule-editor-web)
  and [`cumba-oss-corej-rule-editor-rest`](https://github.com/cumba-oss/cumba-oss-corej-rule-editor-rest).

## Licence

AGPL-3.0-only — see [LICENSE](LICENSE).
