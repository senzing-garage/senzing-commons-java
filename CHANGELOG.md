# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
[markdownlint](https://dlaa.me/markdownlint/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [4.0.6] - 2026-12-11

Security hardening in `TemporaryDataCache`, plus two defects that spotbugs
surfaced in `ZipUtilities` and `JsonUtilities`. SemVer PATCH: no public API
change. The on-disk layout of the temporary part files changes, which is
invisible to callers — the files are written and read within a single
process lifetime and never shared between versions.

### Fixed

- `TemporaryDataCache` reused a single initialization vector for every
  temporary file part. The key and IV were generated once per instance and
  passed to every `Cipher.init` call, so parts sharing a plaintext prefix
  produced an identical encrypted prefix, leaking equality between them.

  Each part now gets a fresh 12-byte nonce, stored as a prefix on the part
  file and read back at decryption time. A new test asserts that every part
  file in a multi-part cache carries a distinct nonce.

  This defect also made the obvious response to the CodeQL alerts below
  dangerous. Switching the transformation to GCM while keeping one shared IV
  would have closed the alerts and made the cryptography far worse: GCM nonce
  reuse under a fixed key masks different data with the same cipher output
  and exposes the key used to compute the authentication tag. The IV had to
  be fixed first.

- The AES key was derived from `randomPrintableText(16)`, 16 characters of
  printable ASCII used directly as a 128-bit key. At roughly 6.5 bits per
  character that is about 105 bits of entropy rather than 128 — not a
  practical break, but a needless reduction. The key is now 16 raw bytes from
  `SecureRandom`.

- Nothing bound a part file to its position in the cached stream. Each part
  was an independent authenticated message under one key, so two part files
  could be exchanged on disk, or one copied over another, and both still
  decrypted and verified cleanly — silently handing the caller reordered or
  repeated data of the correct total length. The adversary able to do this is
  the one the encryption exists to defend against: somebody with write access
  to the spool directory.

  Each part's offset within the stream is now mixed into its authentication
  tag as additional authenticated data. The offset is not written to disk;
  the reader supplies the offset it expects from its own in-memory record of
  the parts, so a part file that has been moved, duplicated or replayed at a
  different position fails verification rather than decrypting at the wrong
  place.

- `ZipUtilities.doZip` discarded the result of `String.replace` when
  normalizing entry path separators — the returned value was never assigned.
  On platforms whose separator is not `/`, entry names kept native separators
  instead of the `/` the ZIP format requires. This affects archives written
  on Windows only; `unzip` already assigned the result correctly.

- `JsonUtilities.iniToJson` read INI files through `FileReader`, which uses
  the JVM default charset, and now reads them as UTF-8 explicitly. **This
  changes behavior** for callers on a JVM whose default charset is not UTF-8:
  an INI file holding non-ASCII values in the platform encoding was
  previously decoded with that encoding and is now decoded as UTF-8. Java 18
  made UTF-8 the default charset, so this affects Java 17 deployments on
  non-UTF-8 platforms.

### Changed

- `TemporaryDataCache` now encrypts with `AES/GCM/NoPadding` instead of
  `AES/CBC/PKCS5PADDING`, resolving three HIGH CodeQL alerts
  ([#6](https://github.com/senzing-garage/senzing-commons-java/security/code-scanning/6),
  [#8](https://github.com/senzing-garage/senzing-commons-java/security/code-scanning/8),
  [#9](https://github.com/senzing-garage/senzing-commons-java/security/code-scanning/9))
  for CBC's padding oracle exposure.

  GCM also authenticates, so a part file that has been truncated, corrupted
  on disk, altered or moved now fails the read instead of yielding corrupted
  data. CBC offered no authentication at all, and the GZIP CRC that might
  have caught accidental damage was never reached: the reader stops after a
  part's recorded length, so the trailer holding the CRC was never read.
  Damage to a spooled upload was returned to the caller silently.

  The check is verify-before-release rather than detect-after: a consumer
  receives either a whole part or an exception, never a prefix of corrupted
  data it has already acted upon and must roll back. Each part is decrypted
  in a single `doFinal` call to make that a property of this class rather
  than of the installed security provider. Streaming the part through a
  `CipherInputStream` would not be sufficient: a streaming decrypt checks the
  tag only at the end of a message, this reader stops after the part's
  recorded length and never reaches it, and a provider that releases
  plaintext from `update` — which the JCE permits, and which BouncyCastle
  does — would hand over unverified data. That was measured, not assumed:
  with BouncyCastle registered ahead of SunJCE, a streaming implementation
  returned a tampered part in full with no exception raised.

  Because a part must be held in memory to authenticate it, its size is
  bounded before it is read: a part file larger than this class could have
  written is rejected on its size rather than loaded. Without that bound a
  spool directory an attacker can write to could induce an
  `OutOfMemoryError`, which is an `Error` rather than an `IOException` and
  would escape the caller — and a file over 2 GiB would do so regardless of
  the heap available.

  The trade is memory, and it is a real increase rather than a rounding
  error. A part is now held in memory while it is decoded — the encrypted
  bytes and the decrypted result both, plus the GZIP buffers above them —
  where the previous streaming decrypt needed only a small fixed buffer.
  Size the heap from the part size on disk, which approaches
  `MAX_CACHE_FILE_SIZE`, and allow a few times that per concurrent reader.

  What has not changed is the property the class exists to provide: that
  cost is bounded per reader and does not grow with the size of the cached
  stream, so arbitrarily large uploads still spool to disk rather than into
  the heap.

  Consumers are still overlapped with producers. Parts are published to
  readers only once complete, so a consumer already lagged the producer by
  one part and continues to process part N while part N+1 is written.
  Decryption of a part is no longer performed while holding the lock the
  producer takes for every byte it writes, so attaching a part does not stall
  the producer.

  [#274](https://github.com/senzing-garage/senzing-commons-java/issues/274).

- Test dependency bumps. These do **not** propagate to consumers — recorded
  for `pom.xml` auditability. Net deltas since 4.0.5:

  - `io.zonky.test.postgres:embedded-postgres-binaries-linux-arm64v8`
    18.7.0 → 19.0.0.
  - `io.zonky.test.postgres:embedded-postgres-binaries-darwin-arm64v8`
    18.7.0 → 19.0.0.

  No runtime dependency changed in this release.

## [4.0.5] - 2026-12-10

Bug-fix release. One defect, a race in `AsyncWorkerPool` that could hang
`close()` forever. SemVer PATCH: no public API change.

### Fixed

- `AsyncWorkerPool.close()` could hang indefinitely. The worker thread decided
  whether to keep running from a condition assembled outside any monitor:

  ```java
  while (this.isBusy() || (!this.isComplete() && !pool.isClosed()))
  ```

  Each of those three reads is individually synchronized and individually
  correct, but nothing holds a lock across all three, so the loop could act on
  a combination that was never true at any single instant. A task submitted
  between two of the reads was lost: the worker saw `isBusy()` as false, a
  caller then enlisted a task and closed the pool, and the stale third read
  ended the loop. The thread exited holding a task nobody would ever run, and
  `close()` waited on it forever through an unbounded
  `while (isBusy()) wait(2000L)`.

  The decision to stop is now made inside the worker's own monitor, atomically
  with the `currentTask` and `complete` reads it depends on, so a task enlisted
  concurrently is always seen and always run. The pool's closed flag is
  deliberately no longer consulted there: it is guarded by a different monitor,
  which `execute()` already holds while enlisting, so reading it from inside
  the worker's monitor would invert that lock order. It is also redundant,
  because `close()` retires every worker.

  Reproduced on a plain JVM with no agent — hangs at iteration 34,329 and
  189,136 of construct/execute/execute/close — and verified fixed over
  1,000,000 iterations of the same shape plus four other pool and task shapes.
  [#264](https://github.com/senzing-garage/senzing-commons-java/issues/264).

### Changed

- `AsyncWorkerPool.close()` now documents what it waits for. It blocks until
  every task already handed to `execute()` has finished, so a task that never
  returns blocks it indefinitely. That is deliberate — a worker cannot be
  stopped safely from outside, and abandoning it would leak the thread and
  discard the result — and is distinct from the defect above, which was waiting
  on a task that had never started.

### Added

- Maven CI on Linux and macOS: the full suite on Java 17 and 21, plus a
  `senzing-install-check` job that runs `findLocationsAcceptsRealSenzingInstalls`
  against a real installation on both `production-v4` and `staging-v4`,
  and fails if it skips.
  [#260](https://github.com/senzing-garage/senzing-commons-java/issues/260).
- Bearer SAST scanning and Trivy dependency scanning, matching the other Java
  repositories.

## [4.0.4] - 2026-12-08

Forward-compatibility release, ahead of Senzing 4.6.0. SemVer PATCH:
no public API change.

**4.0.3 is not broken against any released Senzing.** It accepts
4.4.3 and 4.5.0, which are the shipped versions today. What changes
is the upcoming 4.6.0: its staging builds have stopped shipping
`defaultGNRCP.config`, and 4.0.3 would reject them. This release gets
ahead of that rather than waiting for the Senzing release to break
installations in the field, as happened with `cfgVariant.json` before
4.0.3.

### Fixed

- `SzInstallLocations.findLocations()` no longer requires
  `defaultGNRCP.config`. Senzing 4.6.0 no longer ships a
  comparison-parameter override file — the native library uses its
  own defaults — so requiring it would reject a valid installation:

  ```text
  Senzing config directory appears invalid: /etc/opt/senzing
      defaultGNRCP.config was not found in config directory
  ```

  The required list is now `customGn.txt`, `customSn.txt` and
  `customOn.txt`. This matches `sz-sdk-java`'s `InstallLocations`,
  which made the same change in that repository's PR #418. These two
  classes drifting apart is what produced both this and the defect
  4.0.3 fixed, so they are now deliberately kept in step.

  Verified against real installations: 4.0.3 accepts production
  `4.5.0.26320` and rejects staging `4.6.0.26342`; this release
  accepts both.

  Note that the build number matters, not the version. `4.6.0.26319`
  still ships `defaultGNRCP.config`; `4.6.0.26342` does not. Two
  builds of the same `VERSION` differ, so a version string is not
  enough to reason about what an installation contains.

- Restored 46 trailing `//` comments that an earlier formatter moved
  onto their own line, where they no longer read as describing the
  statement they were written for — in two test classes they labeled
  the wrong statement outright. Comments only; no compiled artifact
  contains them and the javadoc jar is unaffected. The fix is durable
  only under java-coding-standards 0.8.0, adopted in
  [#258](https://github.com/senzing-garage/senzing-commons-java/pull/258),
  which never moves a trailing comment and never lets one change the
  code's layout. `SQLiteConnector.DEFAULT_PRAGMA_FEATURES_LIST` no
  longer needs `// CSOFF` / `// CSON` as a result.

  Closes
  [#253](https://github.com/senzing-garage/senzing-commons-java/issues/253),
  whose audit asked whether a pre-0.8.0 formatter had also deleted
  comments outright: re-checked across every formatting commit in this
  repository's history, and none was ever deleted.

### Added

- `findLocationsAcceptsRealSenzingInstalls` validates discovery
  against REAL Senzing installations rather than a synthetic fixture.
  Every other test in that class builds its fixture from the required
  list itself, so they verify the validation mechanism while following
  whatever the list says — none can tell a list that matches Senzing
  from one that does not, which is how the `cfgVariant.json` defect
  reached a release.

  Point it at installations with the `senzing.test.install.roots`
  system property or the `SENZING_TEST_INSTALL_ROOTS` environment
  variable, as a path-separator-delimited list of installation roots
  or directories containing them; `SENZING_PATH` is used when neither
  is set. It skips when none is found.

  It catches a stale list only where a visible installation actually
  lacks a required file, so its reach depends on which builds are
  available. Against a production and a staging install it fails on
  the staging one and names the build version. It skips in this
  project's CI, which installs no Senzing SDK and runs no Maven at
  all — tracked as
  [#260](https://github.com/senzing-garage/senzing-commons-java/issues/260).

### Changed

- Runtime dependency bump (propagates to consumers via transitive
  resolution):
  - `org.xerial:sqlite-jdbc` 3.53.4.0 → 3.54.1.0.
- Test dependency bumps (do not propagate — recorded for `pom.xml`
  auditability):
  - `io.zonky.test.postgres:embedded-postgres-binaries-linux-arm64v8`
    18.6.0 → 18.7.0.
  - `io.zonky.test.postgres:embedded-postgres-binaries-darwin-arm64v8`
    18.6.0 → 18.7.0.

## [4.0.3] - 2026-11-16

Bug-fix release. One defect, and it blocks consumers outright on
Senzing 4.5.0 and later. SemVer PATCH: no public API change.

### Fixed

- `SzInstallLocations.findLocations()` rejected every Senzing
  4.5.0+ installation. It validated the config directory by
  requiring `cfgVariant.json`, which Senzing 4.5.0 stopped
  installing — it is compiled into the native library instead —
  so discovery failed before any work could begin:

  ```text
  Senzing config directory appears invalid: /etc/opt/senzing
      cfgVariant.json was not found in config directory
  ```

  The check now requires the four config files Senzing still
  installs: `defaultGNRCP.config`, `customGn.txt`, `customSn.txt`
  and `customOn.txt`. The surrounding logic is unchanged — each
  file may satisfy the check from either the config directory or
  the support directory, and a file missing from both is named in
  the error.

  This mirrors the fix already made in `sz-sdk-java`'s
  `InstallLocations` (that repository's PR #400), where Senzing
  confirmed those four files remain installed in 4.5.0. This
  class is the public counterpart of that test-only one, so the
  two had drifted apart.

  **Impact.** Downstream CI had been red since roughly 2026-11-11
  wherever a staging Senzing build moved to 4.6.0 —
  `data-mart-replicator` among them, on every PR and on `main`.
  Nothing involving install discovery could run.

### Changed

- Runtime dependency bump (propagates to consumers via transitive
  resolution):
  - `com.ibm.icu:icu4j` 78.3 → 79.1. Used in exactly one place,
    `IOUtilities`, for `CharsetDetector` and `CharsetMatch`
    character-encoding detection. This is a MAJOR ICU version
    jump; ICU cuts majors on a time-based cadence rather than for
    breaking changes, and the 51 `IOUtilitiesTest` and 109
    `RecordReaderTest` cases that exercise detection all pass
    against 79.1. ICU's own release notes were not reviewed for
    detection-heuristic changes, so a consumer relying on exact
    charset-detection results for ambiguous input should verify
    against its own data.
- Build and test dependency bumps (these do not propagate to
  consumers — recorded for `pom.xml` auditability):
  - `org.sonatype.central:central-publishing-maven-plugin`
    0.11.0 → 0.12.0.
  - `org.apache.maven.plugins:maven-surefire-plugin` 3.6.0 →
    3.6.1.
  - `com.github.spotbugs:spotbugs-maven-plugin` 4.10.4.1 →
    4.10.5.0.
  - `org.jacoco:jacoco-maven-plugin` 0.8.15 → 0.8.16.
- `java-coding-standards` submodule pinned at 0.7.1. No source
  reformatting resulted.

## [4.0.2] - 2026-10-21

Maintenance release. No public API signature changes, but one
behavioral fix — see Fixed. SemVer PATCH bump.

### Fixed

- The `parseCommandLine` overload of `CommandLineUtilities` that takes
  a `boolean ignoreEnvironment` ignored that argument and forwarded a
  literal `false` to the private implementation, so a caller asking to
  skip environment-variable fallbacks still had them applied. The flag
  is now forwarded. **Callers passing `true` that have been relying on
  the environment still being consulted will see a behavior change.**
  The sibling overloads were checked and are correct, and are now
  covered by tests: the four-argument form has no such parameter, and
  the `ignoreEnvOption` form already forwards its own.

### Changed

- Reformatted to `java-coding-standards` 0.7.0 (submodule pin 0.4.1 →
  0.7.0, by way of 0.5.3 which landed on `main` after 4.0.1). 82 of
  106 source files are reflowed; no API or behavior change. One long
  string literal in `TimersTest` was split by hand, because the
  formatter cannot split a literal and the release's deeper
  continuation indent pushed that line past 80 columns.
- Runtime dependency bumps (propagate to consumers via transitive
  resolution):
  - `org.apache.commons:commons-configuration2` 2.15.0 → 2.15.1.
  - `org.xerial:sqlite-jdbc` 3.53.1.0 → 3.53.4.0.
- Test and build dependency bumps (do not propagate to consumers —
  recorded here for `pom.xml` auditability):
  - `org.junit.jupiter:junit-jupiter` 6.1.0 → 6.1.3.
  - `io.zonky.test.postgres:embedded-postgres-binaries-linux-arm64v8`
    18.3.0 → 18.6.0.
  - `io.zonky.test.postgres:embedded-postgres-binaries-darwin-arm64v8`
    18.3.0 → 18.6.0.
  - `org.apache.maven.plugins:maven-compiler-plugin` 3.15.0 → 3.16.0.
  - `org.apache.maven.plugins:maven-surefire-plugin` 3.5.6 → 3.6.0.
  - `org.jacoco:jacoco-maven-plugin` 0.8.14 → 0.8.15.
  - `com.github.spotbugs:spotbugs-maven-plugin` 4.9.8.3 → 4.10.4.1.
  - `org.sonatype.central:central-publishing-maven-plugin` 0.10.0 →
    0.11.0.

## [4.0.1] - 2026-06-17

Maintenance release. No public API changes — SemVer PATCH bump.

### Security

- Fixed
  [GHSA-337m-mw94-2v6g](https://github.com/advisories/GHSA-337m-mw94-2v6g)
  (medium) — _Apache Commons Configuration: StackOverflowError for
  YAML input with cycles_ — by bumping
  `org.apache.commons:commons-configuration2` from 2.13.0 to
  2.15.0.
- Fixed a Zip Slip path-traversal vulnerability (CWE-22) in
  `ZipUtilities.unzip(ZipInputStream, File)`. The method now
  canonicalizes the target directory once and refuses any archive
  entry whose resolved path would escape it (`IOException`
  carrying the entry name). Archives without explicit directory
  entries also now extract correctly — the parent directory for
  each file entry is auto-created on the fly (was:
  `FileNotFoundException`).

### Changed

- Runtime dependency bumps (propagate to consumers via
  transitive resolution):
  - `org.apache.commons:commons-configuration2` 2.13.0 → 2.15.0
    (see Security above).
  - `org.xerial:sqlite-jdbc` 3.53.0.0 → 3.53.1.0.
- Test and build dependency bumps (do not propagate to
  consumers — recorded here for `pom.xml` auditability):
  - `org.junit.jupiter:junit-jupiter` 6.0.3 → 6.1.0.
  - `io.zonky.test.postgres:embedded-postgres-binaries-linux-arm64v8`
    14.22.0 → 18.3.0.
  - `io.zonky.test.postgres:embedded-postgres-binaries-darwin-arm64v8`
    14.22.0 → 18.3.0.
  - `org.apache.maven.plugins:maven-surefire-plugin` 3.5.5 →
    3.5.6.

## [4.0.0] - 2026-04-28

### Changed in 4.0.0

- First general-availability release of the V4 line. No public API
  changes since `4.0.0-beta.3.0`; this release graduates the beta
  line and rolls in test, formatting, and tooling improvements.

#### Bug fixes

- `PropertyReflector.setPropertyValue` previously selected primitive
  setters when assigning a `null` value (the predicate was inverted).
  Beans with non-primitive setters threw `NullPointerException` and
  primitive-only beans threw `IllegalArgumentException`. Fixed the
  predicate so non-primitive setters are preferred for null values.
- `SQLUtilities.getBigDecimal(ResultSet, ...)` (both index and
  column-name overloads) now pre-checks `ResultSet.getObject(...)`
  for null before calling `getBigDecimal`. The xerial sqlite-jdbc
  driver throws on `getBigDecimal` for SQL NULL columns instead of
  returning null per the contract; the pre-check normalizes behavior
  across drivers.
- `SzInstallLocations.findLocations()` set the `isDevelopmentBuild`
  flag based on `installDir.getName()`, which always returns `"er"`
  because the install dir is constructed as
  `new File(senzingDir, "er")` — making the dev-build detection dead
  code. Fixed to canonicalize the path first
  (`installDir.getCanonicalFile().getName()`) so a development build
  whose `er` entry is a symlink to `dist/` is correctly detected.
- `SzInstallLocations` now adds an explicit directory-existence
  check at construction time when the install path is supplied via
  the `File` constructor, matching the documented contract.
- `Registry.lookup(null)` now throws `NullPointerException` per its
  javadoc rather than `NameNotFoundException`.
- `DatabaseType` had three latent bugs surfaced by new tests: a
  missing `break` in `setTimestamp(CallableStatement)`, and
  `sqlLeast` / `sqlGreatest` validating the `first` argument twice
  instead of validating `second`. All three are fixed; the
  corresponding javadoc has also been corrected.
- `SQLiteConnector` URL construction now uses the `file:` prefix when
  in-memory mode is requested even if no file path is given,
  preventing a stray temporary file from being created.

#### Tests and code coverage

- Added `jacoco` and `spotbugs` Maven profiles with shared versions
  and configuration matching other Senzing Java projects (jacoco
  0.8.14, spotbugs 4.9.8.3, findsecbugs 1.14.0).
- Added `system-stubs-jupiter` 2.1.8 (test scope) for environment
  variable stubbing and `System.err` / `System.out` capture in tests
  that exercise expected-error paths. Used programmatically at the
  method level under `@Execution(SAME_THREAD)` plus the appropriate
  `@ResourceLock(Resources.SYSTEM_OUT)` /
  `@ResourceLock(Resources.SYSTEM_ERR)`.
- Added Zonky `embedded-postgres` 2.2.2 (with darwin-arm64 and
  linux-arm64 binaries) for in-process PostgreSQL tests.
- Added or extended unit tests across every package, raising
  aggregate line coverage from **61.1% to 91.6%** and branch
  coverage from **54.1% to 83.4%** (2,150 / 2,150 tests pass).
  Highlights:
  - 13 zero-coverage classes (`Registry`, `OperatingSystemFamily`,
    `TransactionIsolation`, `DatabaseType`, `SQLiteConnector`,
    `PoolConnectionProvider`, `PostgreSqlConnector`, `SzUtilities`,
    `SzInstallLocations`, `Connector`, `ConnectionProvider`,
    `Quantified.Statistic`, and the `RestrictedHandler` inner class)
    are now all ≥90%.
  - `LoggingUtilities`, `SQLUtilities`, and `ZipUtilities` raised to
    ≥82%.
  - `JsonUtilities`, `RecordReader`, `PropertyReflector`,
    `ReflectionUtilities`, `TemporaryDataCache`, and the inner
    `ChainFileInputStream` and `CacheFilePart` raised to ≥85%.
  - `CommandLineUtilities` raised to 90% (up from 67%) — the static
    initializer's JAR-URL parsing was extracted into a
    package-private `extractJarLocation(classUrl, classFqn)` helper
    plus a `JarLocation` record so the parsing can be tested directly
    with synthetic URLs.
  - Polished classes (`SemanticVersion`, `Timers`, `WorkerThreadPool`,
    `ConnectionPool`, `ChunkedEncodingInputStream`,
    `ErrorLogSuppressor.Result`, `AsyncWorkerPool.AsyncResult`,
    `CommandLineOption`, `CommandLineValue`, and the small
    `cmdline` exception classes) all raised to ≥85%.
- Added a local FAQ MCP server (`.mcp.json` →
  `senzing-commons-faq`) at `.claude/faq_server.py` with content
  under `.claude/faqs/<category>/<topic>.md`, queryable via the
  `mcp__senzing-commons-faq__*` tools.

#### Code formatting and tooling

- Adopted the Senzing Java coding standards across every source and
  test file: 80-character line limit; Allman braces for type/method/
  constructor definitions; same-line braces for control flow;
  8-space continuation indent; operators (`+`, `&&`, `||`, `?`, `:`,
  `.`) start the continuation line; reflowed Javadoc prose and
  `@param`/`@return`/`@throws` descriptions to fill near 80
  characters with no orphan continuation words.
- Added the `checkstyle` Maven profile and `checkstyle.xml` /
  `checkstyle-suppressions.xml` configuration. Running
  `mvn -Pcheckstyle validate` reports BUILD SUCCESS across the
  codebase.
- Added the standards documentation under `.claude/`
  (`java-coding-standards.md`, FAQs, and bulk-fix Python scripts)
  to guide future contributions.
- Tightened the short-circuit-`if` rule in the standards: the
  brace-less single-line form is reserved for short-circuit control
  flow only (`return`, `continue`, `break`, `throw`); assignments
  and method calls always use braces, and `if`/`else` pairs always
  brace both branches regardless of body type or fit.

## [4.0.0-beta.3.0] - 2026-03-12

### Changed in 4.0.0-beta.3.0

- Added `SzUtilities.bootstrapSettings()` method to build bootstrap JSON
  settings for Senzing environment initialization without requiring a
  database URI, enabling access to `SzProduct` functionality.
- Added null-checks to existing `SzUtilities.basicSettingsFromDatabaseUri()`
  overloads to fail fast on null URI parameters.
- Fixed trailing comma in JSON example in `SzUtilities` javadoc.
- Added pre-release suffix support to `SemanticVersion` for parsing and
  comparing versions with `-alpha`, `-beta`, and `-rc` suffixes (e.g.:
  `"2.0.0-alpha.2.0"`, `"2.0.0-beta.3.2"`, `"2.0.0-rc.2.1"`).
  Pre-release suffixes are normalized to lowercase.

## [4.0.0-beta.2.1] - 2026-01-29

### Changed in 4.0.0-beta.2.1

- Changed `AsyncWorkerPool` to clear busy state in finally block to
  safeguard against deadlocks on `close()`.
- Added thread-specific override of debug logging in `LoggingUtilities`
- Fixed potential deadlock in `ConnectionPool` and `PooledConnectionHandler`
  by making the error handling of failed connections more robust.
- Fixed error handling in `PostgreSqlConnector` to prevent leaking of
  database connections.

## [4.0.0-beta.2.0] - 2026-01-22

### Changed in 4.0.0-beta.2.0

- Made the `com.senzing.util.SzInstallLocations` class public
- Minor dependency version bumps

## [4.0.0-beta.1.6] - 2025-12-11

### Changed in 4.0.0-beta.1.6

- Added `com.senzing.util.SzUtilities`
- Added support for connection properties to `com.senzing.sql.Connector`
- Added support for connection properties to `com.senzing.sql.SQLiteConnector`

## [4.0.0-beta.1.5] - 2025-12-02

### Changed in 4.0.0-beta.1.5

- Upgraded dependencies
- Added methods to TextUtilities for ranged size of random text generation
- Added date-handling methods to JsonUtilities using standard JSON date strings
- Modified SQLiteConnector to use NOMUTEX open mode to achieve multi-threaded usage,
  allowing multiple connections to access the same file so long as no connection is
  used concurrently in multiple threads.

## [4.0.0-beta.1.4] - 2025-10-22

### Changed in 4.0.0-beta.1.4

- Upgraded dependencies
- Added methods to LoggingUtilities for StackTraceElement formatting
- Cleaned up compile warnings
- Linting and other minor fixes

## [4.0.0-beta.1.2] - 2025-08-12

### Changed in 4.0.0-beta.1.2

- First official V4 beta release
- Upgraded to Java 17 code compatibility
- Upgraded dependencies
- Removed dependencies on Senzing v3.x since this will be used with Senzing v4 tools
- Upgraded `sqlite-jdbc` since `getGeneratedKeys()` support was restored
- Switched from `nexus-staging-maven-plugin` to `central-publishing-maven-plugin`

## [3.3.7] - 2025-10-22

### Changed in 3.3.7

- Updated dependencies:
  - Upgraded `junit-jupiter` from version `5.13.4` to `5.14.0`
  - Added direct dependency to `commons-lang3` version `3.19.0` to override transitive dependency to version `3.17.0` from `commons-configuration2` due to `CVE-2025-48924`
  - Upgraded `maven-compiler-plugin` from version `3.14.0` to `3.14.1`
  - Upgraded `maven-surefire-plugin` from version `3.5.3` to `3.5.4`
  - Upgraded `maven-javadoc-plugin` from version `3.11.2` to `3.12.0`
  - Upgraded `central-publishing-maven-plugin` from version `0.8.0` to `0.9.0`

## [3.3.6] - 2025-08-12

### Changed in 3.3.6

- Eliminated compile warnings
- Updated dependencies:
  - Upgraded `sqlite-jdbc` from version `3.42.0.1` to `3.50.3.0` since
    `getGeneratedKeys()` support was restored

## [3.3.5] - 2025-08-12

### Changed in 3.3.5

- Switched from `nexus-staging-maven-plugin` to `central-publishing-maven-plugin`
- Updated dependencies:
  - Upgraded `commons-csv` from version `1.14.0` to `1.14.1`
  - Updated `jackson-xxxx` dependencies from version `2.19.0` to `2.19.2`
  - Updated `junit-jupiter` from version `5.13.1` to `5.13.4`
  - Upgraded `maven-gpg-plugin` from version `3.2.7` to `3.2.8`

## [3.3.4] - 2025-06-09

### Changed in 3.3.4

- Updated dependencies to newer versions:
  - Upgraded `commons-configuration2` from version `2.11.0` to `2.12.0`
  - Upgraded `junit-jupiter` from version `5.12.2` to `5.13.1`

## [3.3.3] - 2025-04-16

### Changed in 3.3.3

- Updated dependencies to newer versions:
  - Upgraded `commons-csv` from version `1.12.0` to `1.14.0`
  - Upgraded `icu4j` from version `76.1` to `77.1`
  - Upgraded `junit-jupiter` from version `5.11.3` to `5.12.2`

## [3.3.2] - 2024-12-05

### Changed in 3.3.2

- Updated dependencies to newer versions:
  - Upgraded `icu4j` from version `75.1` to `76.1`
  - Upgraded `junit-jupiter` from version `5.11.2` to `5.11.3`
  - Upgraded `maven-surefire-plugin` from version `3.5.1` to `3.5.2`
  - Upgraded `maven-javadoc-plugin` from version `3.10.1` to `3.11.1`

## [3.3.1] - 2024-10-08

### Changed in 3.3.1

- Updated dependencies to newer versions:
  - Upgraded `commons-csv` from version `1.11.0` to `1.12.0`
  - Upgraded `junit-jupiter` from version `5.10.3` to `5.11.2`
  - Upgraded `maven-surefire-plugin` from version `3.3.0` to `3.5.1`
  - Upgraded `maven-javadoc-plugin` from version `3.7.0` to `3.10.1`
  - Upgraded `maven-gpg-plugin` from version `3.2.4` to `3.2.7`

## [3.3.0] - 2024-06-19

### Changed in 3.3.0

- Updated dependencies to newer versions:
  - Upgraded `commons-csv` from version `1.10.0` to `1.11.0`
  - Upgraded `commons-configuration2` from version `2.9.0` to `2.11.0`
  - Upgraded `icu4j` from version `74.2` to `75.1`
  - Upgraded `maven-compiler-plugin` from version `3.12.1` to `3.13.0`
  - Upgraded `maven-surefire-plugin` from version `3.2.5` to `3.3.0`
  - Upgraded `maven-source-plugin` from version `3.3.0` to `3.3.1`
  - Upgraded `maven-javadoc-plugin` from version `3.6.3` to `3.7.0`
  - Upgraded `maven-gpg-plugin` from version `3.1.0` to `3.2.4`
  - Upgraded `nexus-staging-maven-plugin` from version `1.6.13` to `1.7.0`

## [3.2.0] - 2024-02-29

### Changed in 3.2.0

- Added `sqlLeast` and `sqlGreatest` functions to `com.senzing.sql.DatabaseType`
- Updated dependencies to newer versions:
  - Upgraded `junit-jupiter` from version `5.10.1` to `5.10.2`
  - Upgraded `maven-surefire-plugin` from version `3.2.3` to version `3.2.5`

## [3.1.5] - 2024-01-10

### Changed in 3.1.5

- Updated dependencies to newer versions:
  - Updated `icu4j` to version `74.2`
  - Updated `maven-compiler-plugin` to version `3.12.1`
  - Updated `maven-surefire-plugin` to version `3.2.3`
  - Updated `maven-javadoc-plugin` to version `3.6.3`

## [3.1.4] - 2023-12-07

### Changed in 3.1.4

- Added `com.senzing.sql.SQLUtilities.UTC_CALENDAR` to provide a reusable `Calendar`
  instance for working with UTC timestamps in SQL databases for JDBC `getTimestamp()`
  function.
- Added additional constructors for `MissingDependenciesException`.
- Added new functions to `JsonUtilities`:
  - `JsonUtilities.add(JsonObjectBuilder,String,JsonObjectBuilder)`
  - `JsonUtilities.add(JsonObjectBuilder,String,JsonArrayBuilder)`
  - `JsonUtilities.add(JsonObjectBuilder,String,JsonValue)`
  - `JsonUtilities.add(JsonArrayBuilder,JsonObjectBuilder)`
  - `JsonUtilities.add(JsonArrayBuilder,JsonArrayBuilder)`
  - `JsonUtilities.add(JsonArrayBuilder,JsonValue)`
- Changed `sqlite-jdbc` dependency to version `3.42.0.1` to avoid the problematic
  version `3.43.x.x` which carelessly breaks backwards compatibility by removing
  functionality that has been supported for sixteen (16) years.
- Updated runtime and build dependencies.

## [3.1.3] - 2023-10-16

### Changed in 3.1.3

- Added `getDiagnosticLeaseInfo()` method to `com.senzing.sql.ConnectionPool` to
  allow diagnostic analysis of currently outstanding `Connection` leases for
  determining problems when the `ConnectionPool` is exhausted.

## [3.1.2] - 2023-10-13

### Changed in 3.1.2

- Fixed bug in `DatabaseType` for `SQLITE` handing of `setTimestamp()`.
- Added functionality to `LoggingUtilities` to format `StackTraceElement` as
  a stack trace.

## [3.1.1] - 2023-09-13

### Changed in 3.1.1

- Removed dependency on `ini4j` and replaced with Apache `commons-configuration2`

## [3.1.0] - 2023-09-06

### Changed in 3.1.0

- Added `com.senzing.sql.ConnectionPool` class
- Added `com.senzing.sql.SQLUtilities` class
- Added `com.senzing.sql.DatabaseType` class
- Added `com.senzing.sql.TransactionIsolation` class
- Added `com.senzing.sql.ConnectionProvider` interface
- Added `com.senzing.sql.PoolConnectionProvider` class
- Added `com.senzing.sql.PooledConnectionHandler` class
- Added `com.senzing.sql.Connector` interface
- Added `com.senzing.sql.SQLiteConnector` class
- Added `com.senzing.sql.PostgreSqlConnector` class
- Added `com.senzing.naming.Registry` class
- Modified `com.senzing.util.ZipUtilities` with new compression methods
- Updated dependencies to newer versions:
  - Updated ICU4j to version `71.1`
  - Updated Apache Commons-CSV to version `1.9.0`
  - Updated Maven Compiler Plugin to version `3.10.1`
  - Updated Maven Javadoc Plugin to version `3.4.0`
  - Updated Nexus Staging Maven Plugin to version `1.6.13`

## [3.0.3] - 2023-03-10

### Changed in 3.0.3

- Updated dependencies to newer versions.

## [3.0.2] - 2022-11-01

### Changed in 3.0.2

- Updated RecordReader to handle surrounding spaces around quoted strings in
  CSV records
- Updated RecordReaderTest to test for surrounding spaces, leading spaces and
  trailing spaces for quoted strings
- Added JsonUtilities.parseValue() method
- Updated Apache Commons CSV to version 1.9.0
- Changed usage of CSVFormat to CSVFormat.Builder (in according with v1.9.0)

## [3.0.1] - 2022-08-23

### Changed in 3.0.1

- Fixed a bug in `CommandLineUtilities.java` that prevented primary options
  (typically options with no dependencies) from using fallback environment
  variables.

## [3.0.0] - 2022-05-04

### Changed in 3.0.0

- Modified `RecordReader` to eliminate functionality pertaining to entity types.
- Modified `pom.xml` dependency for `g2-sdk-java` for version `3.0.0` or later.

## [2.1.0] - 2022-04-08

### Changed in 2.1.0

- Added `AsyncWorkerPool.isBusy()` function and associated unit tests.
- Added `Timers.getElapsedTime()` function and associated unit tests.
- Minor change to `JsonUtilities.addProperty()` and `JsonUtilities.addElement()`
  to allow conversion of `Set` and `Array` values to be treated the same as
  `List`. It now handles all `Collection` values the same as `List` and all
  `Array` values as lists as well.
- Modified `JsonUtilitiesTest` to validate the changes made to
  `JsonUtilities.addProperty()` and `JsonUtilities.addElement()`.

## [2.0.2] - 2022-03-18

### Changed in 2.0.2

- Added `Timers.getElapsedTime(String)` function to obtain the time for a
  specific named timer.
- Added `AsyncWorkerPool.isBusy()` function to check if a task is currently
  executing.

## [2.0.1] - 2022-03-07

### Changed in 2.0.1

- Updates to `pom.xml` to prevent pulling beta versions of `senzing-sdk-java`
  version `3.0.0` via the Maven dependency range.

## [2.0.0] - 2022-02-03

### Changed in 2.0.0

- Initial production release with complete unit tests
- Added error checking to `com.senzing.util.Timers`
- Added `com.senzing.reflect.PropertyReflector` class
- Added primitive/promoted type functions to `com.senzing.reflect.ReflectionUtilities`
- Renamed JsonUtils to JsonUtilities to be consistent with other utility classes
- Changed version to 2.0.0 for initial production release to indicate
  compatibility with Senzing 2.x (i.e.: `com.senzing.io.RecordReader` will parse
  records as Senzing 2.x expects them)

## [0.7.0] - 2022-01-07

### Changed in 0.7.0

- Added `com.senzing.reflect.PropertyReflector` utility class.

## [0.6.0] - 2021-11-20

### Changed in 0.6.0

- Modified `com.senzing.cmdline.CommandLineOption` to add `isSensitive()`
  function with a default implementation based on the naming of the enum  
  constant being either `PASSWORD` or ending in `_PASSWORD`.
- Changed the semantics of `parseCommandLine()` function in
  `com.senzing.cmdline.CommandLineUtilities` so that it returns the `Map`
  describing the command-line options and takes an optional `List` to
  populate with `DeprecatedOptionWarning` instances if the caller is interested.
- Fixed parameters and `throws` clause on `CommandLineParser.parseCommandLine()`
  to better match `CommandLineUtilities.parseCommandLine()`
- Fixed `throws` clause for `ParameterProcessor.process()` so that it now
  throws `BadOptionParameterException`.

## [0.5.0] - 2021-11-16

### Changed in 0.5.0 (Initial Public Prerelease)

- Initial refactoring from `senzing-garage/senzing-api-server` project
- Added many unit tests
- Unit tests still pending before version `1.0.0` release are as follows:
  - `com.senzing.util.JsonUtils`
  - `com.senzing.util.LoggingUtilities`
  - `com.senzing.util.OperatingSystemFamily`
  - `com.senzing.util.SemanticVersion`
  - `com.senzing.util.ThreadJoinerPool`
  - `com.senzing.util.Timers`
  - `com.senzing.util.WorkerThreadPool`
  - `com.senzing.util.ZipUtilities`
