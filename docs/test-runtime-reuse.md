# Resident Quarkus tests on recycled BuildBuddy runners

A `quarkus_test(reuse_runtime = True)` retains a JVM running upstream Quarkus test
mode (`IsolatedTestModeMain`). Compatible actions publish changed workspace classes
through Quarkus hot reload and select their own test classes with
`TestSupport.runSpecificTestSynchronously`. A different application structure
bootstraps a new session in the same JVM. Each request still augments and starts
its test application; the JVM and the Compose databases remain alive afterwards.
Quarkus's synchronous execution runs the selected class to completion; the
standalone launcher's `fail_fast` option does not interrupt resident class execution.

The application test suites enable this mode by default. Their explicit JVM
checkpoint actions remain available as manual utilities but are not inputs of
resident test actions. Browser, service and RDP suites have separate recycling
keys, so incompatible runtime groups do not replace each other's JVM.

## BuildBuddy owns runner preservation and scheduling

The test execution properties enable Firecracker, `recycle-runner=true`,
`allow-remote-snapshots=true` and `preserve-workspace=true`.
`remote-snapshot-save-policy=always` and `snapshot-read-policy=newest` preserve
the latest runtime, rather than repeatedly resuming an older cold snapshot.
`runner-recycling-max-wait=5s` gives the previous executor a scheduling head
start, subject to BuildBuddy's server-side scheduling-delay limit.

A runner cache miss starts the same resident runtime cold. Tests must remain
correct without reuse. Test data isolation remains the tests' responsibility;
retention does not reset database contents between classes.

## Release the action workspace, retain the runtime

BuildBuddy unmounts the action workspace before recycling a runner. A retained
JVM or container must not hold files on that device.

Bazel model assembly uses upstream persistent-worker input digests to produce
the runtime identity, session plan and file-digest manifests. The identity covers
the configured JDK, JVM flags, worker and system classpath. The resident runtime
stages files on guest RAM outside the workspace, copying only changed digests.
Session generations hard-link their staged classes. No runtime file is rehashed.

Augmentation artifacts arrive in a shared LZ4 SquashFS image, without duplicate
raw application artifacts in the test runfiles. The launcher mounts that image
only while preparing the request and releases it at action exit. The staging
operation reads packed artifacts from that mount and JDK/data from ordinary
runfiles.

The container launcher retains the prepared zstd SquashFS image and sparse ext4
metadata backing file outside the workspace once per image-derived Compose
project. Containerd's standard overlayfs snapshotter reads the compressed image
directly and writes to its metadata filesystem. There is no image pull,
SOCI or layer extraction. Prebaked database directories are retained once and
bind-mounted from guest storage; no Docker volume-population step is used.
Subsequent actions reuse the running daemon and containers.

## Evidence

Every resident test writes `runtime-reuse.txt` and the declared
`test.outputs_manifest/ANNOTATIONS` output:

```text
runtime-reuse.txt
reused: true
result: reused
session: hot-reload
runtime identity: ...
```

Cold actions report `reused: false`, `result: started` and
`session: bootstrap`. A reused runtime with a different session structure
reports `session: bootstrap`. Cached test results describe the original run;
verify reuse with independent uncached actions.

The launcher logs the reused JVM PID, digest synchronization and request timing.
Compose logs container IDs and start timestamps, so consecutive action logs show
whether the databases were retained. Quarkus logs each augmentation's duration.

Runner keys include the runtime-mode version. Bump that version after changing
the retained container layout or configuration. Keep independent checkpoint
creation and ordinary nonresident test lineages separate from resident suites.

Verified with uncached `//web/jvm:BillToResourceTest` actions on 2026-11-09:
invocation `d2b15b1c-b979-4c9a-9cdf-612ee63e84a9` started JVM PID 1810 cold;
`f154c4d3-1e1a-4151-a133-d52becc6ab5e` reused that PID through hot reload,
retained all four Compose container IDs and start times, and copied zero of
15,020 staged files. All four methods passed. The warm test action took
54.505 seconds, compared with 138.203 seconds for that cold action.

Invocation `fdec9562-6cc6-455f-974a-34e660af67b1` passed all 11 focused
unit, rule, augmentation, API and browser targets. Its API action reused PID 1810
in 53.255 seconds. `SignInBrowserTest` reused PID 1819 from the preceding
`VendorBrowserTest` action, retained all four containers, copied four changed
files and passed all three methods in a 95.509-second action. This verifies
cross-class reuse as well as repeated execution of the same class.
