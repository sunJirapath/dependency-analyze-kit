# Changelog

Notable changes to dependency-analyze-kit. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and versions follow [Semantic Versioning](https://semver.org/).

## [Unreleased]

## [0.2.0] - 2026-12-06

### Upgrade notes from 0.1.0

- **`failOnUnused` fails closed.** In 0.1.0 it failed only on `UNUSED_CANDIDATE` verdicts. It now also fails when
  the analysis is incomplete: any `UNKNOWN` verdict, no current full-context probe evidence (no `@SpringBootTest`,
  slice tests only, or only probe files from an earlier build), a probe capture failure, or an analysis error.
  A build that passed with `-Ddak.failOnUnused=true` can now fail. Run once without the gate and read
  `analysis.reasons` in `report.json`.
- **More dependencies are `UNKNOWN` instead of `UNUSED_CANDIDATE`.** A dependency is retained as `UNKNOWN` when it
  is declared `test` or `provided` and has no usage evidence, when one of its own jars (any classifier) has a
  non-empty `META-INF/services/*` file, or when its `spring.factories` has entries other than
  `EnableAutoConfiguration` (listeners, `EnvironmentPostProcessor`s, failure analyzers). Auto-configuration
  registrations (`EnableAutoConfiguration`, `META-INF/spring/*.imports`) retain it only until the probe has matched or
  unmatched auto-config evidence for that artifact. Together with the stricter gate above, an `UNKNOWN` verdict now
  fails `failOnUnused`.
- **`report.json` has a versioned envelope.** The top level is now `schemaVersion` (`1`), `tool` (`name`,
  `version`), `analysis` (`status` `COMPLETE` or `INCOMPLETE`, `reasons`), `probeReports`, `contexts` and
  `dependencies`. 0.1.0 had only `probeReports` and `dependencies`. Dependencies, evidence and contexts are sorted.
- **Reactor report paths.** In a multi-module build each module now writes
  `<outputDirectory>/<groupId>/<artifactId>/report.json` instead of `<outputDirectory>/report.json`, so modules
  sharing one directory no longer overwrite each other. Single-module builds keep `<outputDirectory>/report.json`.
- **Probe and report directories are separate.** In 0.1.0 one `outputDirectory` named both the probe files the goal
  read and the report it wrote. The goal now reads probe files from `-Ddak.outputDirectory`, or by default from
  `${basedir}/target/dependency-analyze-kit` where the probe writes them; a POM `<outputDirectory>` moves only
  `report.json`. A value written in the POM still wins over `-D` (see the README's Configuration section).
- **Upgrade the probe with the plugin.** Probe files must carry the producing module's directory and a capture time
  from the current build. Files written by the 0.1.0 probe, by another module, or by an earlier build are skipped.
- **Condition messages are omitted by default.** Unmatched-condition messages can contain property values, so the
  probe now records only the condition class. Pass `-Ddak.includeConditionMessages=true` to the test JVM to get the
  raw messages back.

### Added

- Gradle plugin (`dependency-analyze-kit-gradle-plugin`), applied from the buildscript classpath (no plugin marker
  artifact). It runs `dependencyAnalyzeKit` as part of `check` and writes `build/dependency-analyze-kit/report.json`.
  Its integration test runs on Spring Boot 3.5.16 and 4.0.8.
- Beans injected into non-framework startup runners and listeners, and into Flyway/Liquibase migrations, are credited
  as `used by startup bean '...'`: a migration-only service keeps its JDBC starter.
- A failed probe capture leaves a marker without error details; the analysis is then `INCOMPLETE`, also when the
  marker's capture time is ahead of the build's clock.
- `spring.factories` entries other than `EnableAutoConfiguration` (listeners, `EnvironmentPostProcessor`s and so
  on) keep their dependency `UNKNOWN`, unless stronger usage evidence exists; auto-configuration registrations alone
  still give way to auto-config evidence.
- Gradle: stale probe files are rejected (modification time and `capturedAt` must be at or after the build's start);
  `dak.outputDirectory` must be strictly inside the build directory, and an unsafe path fails before anything is
  deleted or written; scopes the Gradle report cannot judge (`compileOnly`, local `files(...)`) make the analysis
  `INCOMPLETE`; dependency constraint edges are not reported as dependencies.
- Input limits: class and probe files over 16 MiB, jars over 256 MiB or with more than 100,000 entries, and a scan
  over 100,000 paths are rejected, and malformed class files are an analysis error, never zero usage.
- `scripts/verify_real_projects.py` (with unit tests) builds real Maven and Gradle projects with the plugin and checks
  the reports; it is a development tool and is not part of any released artifact.
- Release workflow: tags must be `vX.Y.Z`; the Gradle integration tests run first, in a job without secrets;
  actions are pinned to commit SHAs, the versions plugin to 2.25.3, and the token is read-only. The job that holds
  the signing key restores no dependency cache.

### Changed

- Every classifier variant of a dependency (for example a module and its `test-jar`) is scanned for class
  references and registrations; a later variant never takes a class from another dependency's first jar. In Maven,
  a `test-jar` no longer leaves the module's compile artifacts without an owner: every owner found when a
  dependency declared `test` anywhere counts as test-scoped is kept, and artifacts left without one are judged by
  the declaration that reaches them.
- Problems found while reading bean evidence (an unresolved location on a reached bean) now appear in
  `analysis.reasons` and fail the gate, even when every dependency has other usage evidence.
- Nested `report.json` objects keep a fixed key order, so equal analyses give equal bytes, and verdict summaries no
  longer depend on the order evidence was read.
- More starters and libraries are recognized as used or ignored (embedded servers, web starters, Spring Cloud
  clients, tracing bridges, Kotlin support, SPI plugins); see the README's verdict table.

### Fixed

- Many false `UNUSED_CANDIDATE` verdicts found in field testing: shared jars, shaded copies, sibling-module beans,
  annotation-only usage, runtime-scoped claimants and jars under a Windows junction.
- README: the precedence of POM values over `-D`, the `USED_AUTOCONFIG` list, the released version, and
  known gaps (transitive registrations, singletons registered without a bean definition).

## [0.1.0] - 2026-10-16

First release on Maven Central: the Maven plugin (`dependency-analyze-kit-maven-plugin`) and the Spring probe
(`dependency-analyze-kit-spring-probe`), with integration tests on Spring Boot 3.5.16 and 4.1.1.

[Unreleased]: https://github.com/sunJirapath/dependency-analyze-kit/compare/v0.2.0...HEAD
[0.2.0]: https://github.com/sunJirapath/dependency-analyze-kit/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/sunJirapath/dependency-analyze-kit/tree/v0.1.0
