# Resident Quarkus tests on recycled BuildBuddy runners

A `quarkus_test(reuse_runtime = True)` retains a JVM running upstream Quarkus test
mode (`IsolatedTestModeMain`). Compatible actions publish changed workspace classes
through Quarkus hot reload and select their own test classes with
`TestSupport.runSpecificTestSynchronously`. A different application structure
bootstraps a new session in the same JVM. The structure includes the names of the
files in each reloadable workspace dependency (a library or frontend module, not the
application or its test classes): a session's application model lists those
modules' files once (`ResolvedArtifactDependency.getContentTree`,
`DirectoryPathTree.getResourceNames`), so a hot reload could not serve a file a
later build adds, such as a frontend bundle named by its content hash. A build
that adds or removes such a file starts a new session; one that only changes file
contents reuses the running one. Each request still augments and starts
its test application; the JVM and the Compose databases remain alive afterwards.
Quarkus's synchronous execution runs the selected class to completion; the
standalone launcher's `fail_fast` option does not interrupt resident class execution.

The application test suites enable this mode by default. Browser, service and RDP suites have separate recycling
keys, so incompatible runtime groups do not replace each other's JVM.

## BuildBuddy owns runner preservation and scheduling

The test execution properties enable Firecracker, `recycle-runner=true`,
`allow-remote-snapshots=true` and `preserve-workspace=true`.
The application's `.bazelrc` sets `remote-snapshot-save-policy=none-available`
and `snapshot-read-policy=local-first` through `test --remote_exec_header`
overrides. Executors prefer cached local manifests and chunks, fall back to
remote snapshots, and avoid creating another remote snapshot when a usable one
exists. BuildBuddy can still refresh default-branch snapshots according to its
write interval. A newly fetched remote manifest is cached locally for later runs.

The original action properties (`always`/`newest`) remain in the platform solely
to preserve existing snapshot keys. BuildBuddy's documented header overrides take
precedence without changing that key. Changing or removing the action properties
would unnecessarily discard the existing warm snapshot lineage.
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
the configured JDK, JVM flags, worker and system classpath, and nothing else: it
names no suite or target, so tests of any suite with the same JVM share a runtime.

The tests of one suite share their deps and application under test, so a
`quarkus_test_model` assembles their TEST model once (`assemble-model`), with
the identity's entries, the staged file digests and the dev module digests they
share. Each test names it as its `test_model` and runs only `plan-test-session`:
its action reads the suite's files, the test's JVM configuration and the test's
data, adds the configuration to the identity's entries and the data's digests to
the staged files', and selects the test's classes from the dev module digests.
The identity is the one hash it would be if one action computed it whole.

The resident runtime stages files on the guest's root disk outside the workspace, copying only
changed digests. That disk outlives each action and is saved with the VM
snapshot, so staged files stay out of guest memory and memory snapshots.
Session generations hard-link their staged classes. No runtime file is rehashed.

Augmentation artifacts are ordinary test runfiles. The executor links unchanged
inputs from its file cache, and the staging operation copies them from the
action's runfiles.

The container launcher retains the prepared zstd SquashFS image and sparse ext4
metadata backing file outside the workspace once per image-derived Compose
project. Containerd's standard overlayfs snapshotter reads the compressed image
directly and writes to its metadata filesystem. There is no image pull,
SOCI or layer extraction. Prebaked database directories are retained once and
bind-mounted from guest storage; no Docker volume-population step is used.
Subsequent actions reuse the running daemon and containers.

## Reuse only intact services

An action reuses a retained container only while it is still running, has never
restarted, and, for a prebaked service, its data was copied from a prebaked
directory with this action's content digest (the rule's
`PrebakedServiceDataDigest` action). Any other container is removed with its
volumes, and a prebaked service's retained data is discarded unless its own
container is reused: a server that crashed, or stopped outside the action that
ran it, leaves data no later action may start from. The service then starts
anew from a fresh copy of the action's prebaked directory, which is copied whole
or not at all. When any service is replaced this way, the retained runtime is
terminated and starts cold, because its application connected to and migrated
the service that was replaced. The launcher logs each discarded container with
its state, and each discarded data directory.

A container judged reusable can still stop as the action starts: a runner
resumed from a snapshot can stall a retained SQL Server long enough for its own
scheduler watchdog to abort it (the non-yielding scheduler assertion in
`sosschedmon.cpp`). When the services then fail to become ready and a retained
container has stopped, that container and its data are discarded the same way
and the project is started once more from fresh prebaked data. A second failure
fails the action.

After `compose up`, the launcher waits for each service's readiness line (its
`io.quarkus.devservices.compose.wait_for.logs` label) before it synchronizes the
runtime's runfiles. That copy runs on every processor, and a database still
starting beside it can miss its own startup deadlines: SQL Server exits with
"Failed to load LSA", and Quarkus, finding no running Compose service, starts
plain containers of its own without the prebaked databases. A failed Compose
startup stops the launcher before synchronization. The readiness scan includes
stopped containers.

A machine resumed from a snapshot in BuildBuddy's cache fetches each page of its
memory the first time it is touched. On such a machine the guest kernel's share
of a cold SQL Server start measured 15-45 s, against about 5 s of the server's
own work, and the server sometimes exits at its loader's deadline ("Failed to
load LSA") before it opens a database file. A service that exits before its
readiness line is therefore started once more with `docker start`, keeping its
data; that start is not a restart policy's restart, so later actions still
reuse the container. A service that exits again, or whose log ends without its
readiness line while it is still running, fails the action and prints its
container log.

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
the retained container layout or configuration. Keep ordinary nonresident test
lineages separate from resident suites.

The following uncached actions used the original `always`/`newest` policies on 2026-11-09:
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

The `none-available`/`local-first` overrides were verified with invocation
`dd8e1660-2786-4c6b-816c-90b39e2f3ea5`: it resumed the existing snapshot,
reported 352 local input-cache hits, fetched inputs in 122 ms and completed its
test action in 56.374 seconds. Snapshot version 4 remained unchanged, with no
local or remote snapshot save requested.

After strengthening the bill-to grid assertion to check the complete returned
record, invocation `ce9ba3b1-ecc3-4fc7-b52d-5812e488d0bb` passed all four methods
in a 45.817-second test action (54.773 seconds including the build). It retained
the snapshot key, JVM PID 1810 and four container IDs, copied three changed files
out of 15,020 in 24 ms, fetched inputs in 593 ms and augmented in 9.704 seconds.
Both runs resumed the same snapshot saved by invocation
`2b2aa07a-2384-4057-8e7a-3e19d60fbc33`; the edited test did not require saving a
replacement snapshot. Individual timing differences are not a controlled speedup
measurement. An older snapshot can require applying the same code changes on
each run; current declared inputs are synchronized before tests execute.
