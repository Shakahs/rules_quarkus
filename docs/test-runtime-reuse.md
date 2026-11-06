# Quarkus test runtime reuse on BuildBuddy

The public `quarkus_test` macro runs the JUnit/Quarkus JVM directly in the
BuildBuddy guest. It no longer builds, publishes, pulls, or runs a Quarkus test
container. Quarkus Dev Services can still use containers through the existing
SOCI-enabled Docker helper.

## Bazel owns compatibility and test invalidation

The existing application-model aspects supply the explicit TEST graph and the
configured Bazel JDK. `QuarkusModelAssembly` produces a `.runtime-key` alongside
the model, using the input digests supplied to its persistent worker by
BuildBuddy. It includes the JDK, model artifacts, runtime classpath, declared
data, environment, JVM flags, and worker/launcher implementation. There is no
test-time scan hashing the entire classpath.

The key excludes test selectors. Tests with identical runtime inputs can select
different classes in the same resident application. Different compiled test
libraries currently produce different keys; the matching-runtime fixture does
not prove reuse across ERP classes that have different runtime dependencies.
Bazel retains its ordinary per-target test invalidation and caching.

## Runtime files and process lifetime

`test_worker_launcher.sh.tpl` probes the existing guest-local worker socket for
the declared runtime key. A live compatible worker is reused. Otherwise it
closes incompatible workers through their existing shutdown endpoint and starts
a new JVM. A missing VM snapshot follows this same cold-start path.

On cold start, the launcher copies the rule's declared runfiles to
`/tmp/rules-quarkus/<runtime-key>/runfiles`, dereferencing runfiles symlinks.
The JDK, classpath, application model, launcher and declared test data therefore
live outside `/workspace`. This copy happens only when starting a runtime, not
for every request. The rule emits the file list from its Bazel runfiles; it does
not discover undeclared files at execution time.
Tests request 20 GB of guest scratch space by default for the staged runtime;
an explicit consumer disk reservation takes precedence. Replacing an
incompatible live runtime also removes its staged files after shutdown.

This placement is required by BuildBuddy's Firecracker lifecycle: after an
action, it unmounts the workspace device before recycling the VM. A JVM with
mapped JDK libraries or open classpath files on that device prevents unmounting.
`preserve-workspace=true` preserves contents, but does not skip that unmount.
Invocation `04209f99-456b-4cd4-b979-b737920573d8` verified this with VFS disabled:
both separate test actions passed but recorded cold starts, and the guest log
reported `Failed to unmount workspace: device or resource busy`. The log blob
is `40b8cc2cf7646f0a4c65cb7c5c4c0b665217c5e9f320175a79c2ab1001274317/35539`.

The test actions keep VFS disabled and workspace preservation enabled. Model
assembly workers also use VFS disabled, preserve workspace inputs, and clean
obsolete inputs with `clean-workspace-inputs=*`, allowing BuildBuddy to supply
the complete input-digest metadata.

The current action's client sends its selectors and environment through the
existing `GuestTestWorker` connection. The upstream `bazel_worker_java` handler
owns request execution and output capture. `SessionConsoleCommand` keeps one
JUnit launcher session open, and the existing Quarkus session extension retains
the application between compatible requests. Reports and artifacts are written
to the current action's output paths. Business state must remain isolated by
the tests.

## Evidence recorded for each action

Each executed test writes `runtime-reuse.txt` and
`TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR/runtime-reuse.part`. Bazel concatenates
the latter into the declared plain-text `test.outputs_manifest/ANNOTATIONS`
action output:

```text
runtime-reuse.txt
reused: true
result: reused
runtime identity: ...
```

A cold start records `reused: false` and `result: started`.
`reuse_runtime=False` uses the ordinary one-shot launcher and records
`result: reuse-disabled`. The captured test log includes JVM PID, start time,
and the fixture's application UUID. Cached test results describe their original
execution, not a fresh reuse decision.

The generated-launcher fixture checks application identity, independent
reports/output destinations, and warm/disabled annotations within one action.
Invocation `68110470-974f-41c0-983e-e4ef601bfded` passed that fixture and the
Quarkifier tests for the direct-JVM implementation before cold-start staging.
It is not cross-action evidence. Cross-action verification requires uncached,
independent REAPI test actions with the same runtime key, an uploaded
`reused: true` annotation, and matching JVM/application identities.

## Verified staged-runtime results

Invocation [`2d806f15-2ffb-4b53-b41c-0b5bd5d28c8d`](https://app.buildbuddy.io/invocation/2d806f15-2ffb-4b53-b41c-0b5bd5d28c8d)
passed all three fixture targets, each run three times with uncached results.
The existing invocation-UUID reuse report retrieved six independent Quarkus
actions: three cold starts and three warm reuses, with no missing or malformed
Quarkus evidence. The outer launcher-check target is excluded from those reuse
counts because its requests execute within its own action.

The first selector's cold action and both selectors' warm actions recorded JVM
PID `4528`, start time `1793958411831`, and application UUID
`94240882-3c80-4d39-a495-ccbdcc538518`. Their common runtime key was
`00210b60feef73f059a5945a1e4ee1eb60a6769f415962eab7c4369149a9b63c`.
The uploaded warm `ANNOTATIONS` blob,
`b48bd0550b10e0115c8f630f19587be847c88725112931dace63e80c659c7b67/129`,
was independently downloaded with `bb download` and contains `reused: true`.
BuildBuddy also reported successful local and remote snapshot saves after the
initial cold action. The second selector asserts that both the JDK and its
loaded test classes reside under `/tmp/rules-quarkus`.

These results verify direct-JVM reuse across separate hosted REAPI actions and
different selectors sharing a runtime. They do not establish compatibility
between different compiled ERP test libraries, or a full repository gate pass.

The complete consumer gate was attempted with `./test.sh` in invocation
`30c2f42d-cbe2-4617-86df-3070ba0368df`. It did not pass: ERP actions reported
Compose container health-check timeouts during application discovery, and the
Bazel server subsequently received a terminate signal (client exit 37). The
last progress output recorded 153 of 288 targets completed. This is not a
successful repository gate or evidence of ERP cross-class reuse.

The focused `quarkifier_test_3_40` gate passed in invocation
`e329057d-f171-49c9-a820-748f08608d82` using its cached passing result. The
consumer cannot load the vendored `pmd_test_3_40` target because its
`@net_sourceforge_pmd` repository is unavailable; invocation
`7bc51b1b-38d7-4e4d-9e26-6df2b132aa6d` records that analysis failure.
