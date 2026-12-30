# Changelog

All notable changes to this project will be documented in this file.

## [Unreleased]

## [3.4.2] - 2026-12-30

- Restore `maven-war-plugin` to `3.4.0` in WildFly smoke POMs.

## [3.4.1] - 2026-12-30

- Unwrap `ServletException` causes safely and skip standard non-`ErrorResponse` 4xx Spring client exceptions in `DebugBundleExceptionResolver`, while explicitly keeping `ConversionNotSupportedException` (HTTP 500) captured.
- Skip `captureException` in Jakarta and Javax `DebugBundleServletFilter` only when the response is already committed with a 4xx status, inside a fail-open `try/catch`.
- Handle blank `getSimpleName()` on anonymous `Throwable` subclasses in `EventFactory.safeThrowableMessage`.

## [3.4.0] - 2026-12-25

- Expand mandatory telemetry privacy redaction to cover database/broker connection strings, provider tokens, RSA PEM private keys, acronym-style compound sensitive keys, valid SSNs, and percent-encoded assignments, verified against the updated privacy conformance corpus.
- Harden bounded HTTP transport/remote-config handling, event delivery, and Jakarta/Javax/Spring Boot servlet web request capture.

## [3.3.1] - 2026-12-14

- Skip capturing routine 4xx HTTP exceptions (`ErrorResponse`/`ResponseStatusException`, `@ResponseStatus(4xx)`, and 4xx `WebApplicationException`) as `backend_exception` in Spring Boot and Jakarta/Javax JAX-RS adapters so expected 4xx traffic flows through `request_event` and project capture policy while preserving 5xx and uncaught server failure capture.

## [3.3.0] - 2026-12-13

- Add server-side security decisions with an identity-free mode. Redact security source secrets and reference keys in telemetry.

## [3.2.0] - 2026-11-25

- Add exact-key privacy to capture and web relays and expose it in Spring Boot configuration.

## [3.1.4] - 2026-11-15

- Preserve invalid-return fallback when optional evidence is both malformed and oversized; cover mixed evidence fields with the shared hook-budget corpus.

- Preserve application `beforeSend` redaction when optional exception evidence exceeds the combined 32 KiB UTF-8 JSON limit. Reduce optional evidence before invalid-return fallback, retain the replacement primary and ordinary custom context, and remove a related typed reference. Exact-boundary and malformed-return regressions cover the unchanged receiving contract.


## [3.1.3] - 2026-11-15

- Align installation, initialization, integrations, first-event verification and configuration documentation with the shared SDK pattern. Keep credentials, delivery modes and runtime lifecycle requirements explicit.
- Runtime APIs and capture behavior are unchanged; this patch updates distributed documentation and package version metadata.


## [3.1.2] - 2026-11-09

- Redact standalone organisation invitation and ownership-transfer credentials from free text before retention or transport, using the shared 27-case privacy corpus. Preserve capture APIs, event schemas and supported platform floors.
- Existing installations adopt this protection when explicitly upgraded.

## [3.1.1] - 2026-11-06

- Read duplicate-capture metadata from the protected SDK snapshot, preserving primary exceptions without invoking application-defined map accessors.
- Final audit: terminate pending text traces at native/filtered JUL record boundaries, atomically bound and expire orphan summaries, preserve ERROR-only hosted admission, and record cross-path identity only after accepted queue handoff. Deploy the hosted classifier before upgrading this SDK.

- Fix WildFly/JBoss redirected stderr assembly for module/classloader/version-prefixed frames, causes, suppressed exceptions and native/proxy frames. Retain bounded redacted orphan context; isolate requests and correct GET/POST suppression. Preserve native Logback error evidence and scoped logger/middleware identity.
- Existing event schemas remain compatible; complete exception inputs may create new future fingerprints. Consumer installations require an explicit upgrade.

## [3.1.0] - 2026-11-01

- Release 3.1.0 evidence: native cause/suppressed graphs, bounded frames,
  smaller hook-free uncaught evidence, retained stderr provenance, monotonic
  revocable operation scopes and explicit bounded recovery observations.
- Negotiate support on existing config/ACK requests; preserve legacy receivers,
  enforce final capture policy and account diagnostic ownership until ACK/drop.
  Batch actual UTF-8 request bytes without repeating hooks on retained tails.
- Preserve browser evidence/context through maintained relays and wrappers, with
  server identity, downstream proof intersection, bounded native reads and one
  forwarding budget. Boolean custom forwarders no longer create completion
  markers without complete acceptance proof; their accepted delivery stays compatible.
- Preserve legacy async request correlation while revoking new execution ownership.

- Bound native ingestion/config replies to 256 KiB before parsing, require UTF-8
  identity encoding and cancel stalled streaming bodies at the existing request
  deadline. Preserve ordinary transport/config status, headers and retry timing.

- Validate complete hook envelopes using the vendored accepting Draft 7 schema;
  own bounded native JSON results without application serializers. Keep invalid
  or throwing-hook fallback, but withhold exhausted/unavailable validation and
  privacy failures without restoring content the hook removed.
- Preserve standard read-only JDK map/list views on the existing hook worker;
  delegated callbacks retain that worker's existing callback responsibility.
  Direct foreign carriers are withheld without invoking their iterators.

## [3.0.1] - 2026-09-26

### Fixed

- Apply configured ingestion request timeouts to the actual HTTP request; use the documented five-second default and a sixty-second ceiling.
- Release queued events after a contended close without waiting on application threads; ignore late send results after close. Honor HTTP-date and service-failure retry hints.
- Bound numeric HTTP retry hints before duration conversion to prevent overflow; preserve safe fallback for invalid hints.

- Require a valid canonical acknowledgement from built-in HTTP delivery; retain the full batch and back off for missing or malformed responses. Preserve bodyless file and explicit custom transport compatibility.

## [3.0.0] - 2026-09-25

### Breaking changes

- Filter ineligible log records before event construction, redaction, and `beforeSend`; run admitted `beforeSend` callbacks on the background delivery worker after sampling and suppression. See [Java 3.0 migration](MIGRATION-3.0.md) for changed hook timing and caller-thread assumptions.
- Move batch-full HTTP and local file delivery off capture threads into a bounded, priority-aware worker. Exceptions, ERROR logs, and incident-eligible failed requests can displace queued warnings. An all-error burst is rejected without a queue scan or exception rendering once capacity is exhausted. Queue pressure can discard events and emits a bounded aggregate when transport permits.
- Scan sensitive text assignments in one pass on accepted events and keep evicting lower-priority queued events until an admitted event fits both queue limits; the byte cap also holds when one higher-priority event is larger than one displaced warning.

### Safety

- Snapshot exception messages, original stacks and causes through bounded weak handles on the existing delivery worker. Capture no longer runs blocking exception getters or waits for an application-held Throwable monitor. Collected inputs produce an explicit safe unavailable-details fallback; shutdown never waits for an accessor.
- Charge protected exception snapshots and valid hook replacements incrementally before another callback runs. Preserve finalized payloads and custom event IDs across retries, and drop over-budget replacements without restoring original content.

### Added

- Optional request-scoped INFO breadcrumbs attached to captured exceptions, structured JUL `Throwable` capture, bounded redirected Java stack assembly, and explicit global-hook shutdown.
- The Maven Central release workflow now requires the installed WildFly Jakarta and Javax stack-assembly smoke before publication.

## [2.0.0] - 2026-09-21

### Security

- Enforce native `telemetry-privacy-v1` checks before context and probe retention, after `beforeSend`, and before buffering, transport, and browser relay. Custom keys extend the mandatory baseline.

### Changed

- Add source verification lanes for Java 27 and Spring Boot 4.1 while retaining older Java and Spring Boot 3 compatibility.

## [1.4.0] - 2026-09-12

### Changed

- License first-party SDK code under Apache-2.0 and ship consistent package licensing metadata and license text.

## 1.3.1 - 2026-08-27

- Emit Java runtime memory using the canonical `rss`, `heap_total`, `heap_used`, `external`, and `peak` fields, and keep JVM-specific facts under `framework_extras` so captured exceptions pass strict ingestion validation.
- Validate `beforeSend` runtime mutations against the canonical runtime-memory shape before queueing them.

## 1.3.0 - 2026-07-28

- Added the universal `DebugBundleBeforeSend` event hook and canonical object wrapping for scalar/list probe values.
- Reconcile connected ingestion acknowledgements per event, retaining only retryable rejections and withholding delivery health when no event was accepted.
- Added executable Jakarta and Javax WildFly multi-WAR release lanes and a self-contained javaagent artifact while retaining explicit adapter requirements for request capture.
- Enforce at least 80% coverage for every production Java source file and run the gate across the supported Java 21 and 26 release lanes.

## 1.2.0 - 2026-07-17

- Corrected the semantic release line for browser-relay analytics support. Relay handlers accept credential-free `analytics_event` envelopes while preserving only the required analytics correlation fields and stripping browser-supplied credentials.

## 1.1.2 - 2026-07-17

- Added browser-relay support for `analytics_event` envelopes, preserving only the analytics correlation fields needed for aggregation while continuing to strip browser-supplied credentials.

## 1.1.1 - 2026-06-19

- Normalized canonical event-envelope emission so custom app context now stays in envelope `context`, request events avoid legacy payload extras, and installed projects stop tripping malformed ingestion rejects after upgrade.

## 1.1.0 - 2026-06-08

- Added path-scoped immediate client-error incident promotion support in the shared remote capture-policy handling so explicitly configured `4xx` routes can emit standalone `request_event` incident signals without widening the status globally.
- Preserved `5xx` handling while keeping unpromoted client-error request telemetry context-only under repeated traffic across the Java SDK family, smoke fixtures, and published-install guidance.

## 1.0.0 - 2026-05-31

- Promoted the Java SDK family to stable `1.0.0` across the core client, servlet and JAX-RS adapters, Spring Boot starter, javaagent, release smoke fixtures, and published-install documentation.

## 0.1.3 - 2026-05-29

- Added `OPTIONS /debugbundle/browser` preflight support and matching CORS headers across the shared relay implementation, servlet adapters, and Spring Boot handler so split-host browser relay works for explicitly allowed origins.

## 0.1.2 - 2026-05-27

- Hardened the Maven Central release workflow with published-state validation so full-family releases skip safely when the target version already exists and fail closed on partial publication.
- Added a Java SDK configuration reference covering support labels, config precedence, dependency alignment, relay behavior, service naming, startup status semantics, and app-driven verification.
- Added an app-driven published-artifact smoke path and refreshed the smoke fixtures, release docs, and embedded SDK metadata for the aligned `0.1.2` release.

## 0.1.1 - 2026-05-25

- Expanded the Java SDK from Spring Boot-only coverage to a framework-neutral core with Spring Boot, servlet, JAX-RS, WildFly/JBoss, and javaagent bootstrap modules.
- Added Jakarta and Javax servlet adapters with request capture, per-WAR service isolation, browser relay servlets, and local/connected transport support.
- Added Jakarta and Javax JAX-RS adapters with request/response capture, fallback exception mappers, and route/resource metadata when available.
- Added shared browser relay compliance coverage, including same-origin validation, credential stripping, durable spool behavior, server-side project-token forwarding, and vendored fixture parity.
- Added startup javaagent bootstrap for config loading, uncaught exceptions, and JUL/JBoss LogManager-compatible logging.
- Added WildFly/JBoss multi-WAR smoke fixtures and updated public Java, setup, and SDK index documentation.

## 0.1.0 - 2026-05-21

- Initial repository scaffold.
- Initial core Java SDK facade, buffered event client, file/HTTP transport selection, and redaction pipeline.
- Initial Spring Boot starter scaffold with servlet request and exception capture wiring.
