# Quarkus test runtime reuse on BuildBuddy

The public `quarkus_test` macro runs Quarkus tests directly in the BuildBuddy
guest. With `reuse_runtime` enabled, consecutive test actions on one recycled
guest share one resident JVM running upstream Quarkus's test mode
(`IsolatedTestModeMain`, the runtime behind `quarkus:test`), as upstream runs a
whole module's test suite in a single JVM. Quarkus Dev Services can still use
containers through the existing SOCI-enabled Docker helper.

## Bazel owns compatibility and test invalidation

The existing application-model aspects supply the explicit TEST graph and the
configured Bazel JDK. `QuarkusModelAssembly` produces a `.runtime-key` alongside
the model from the input digests BuildBuddy supplies to its persistent worker.
The key covers what the runtime's JVM keeps: its JDK, its flags (the
runtime's own, the declared build properties' and the test's `jvm_flags`, from
`quarkus_test_impl.bzl`'s `_TEST_RUNTIME_JVM_FLAGS`) and its system class path:
the worker jar and the runtime jar's `Class-Path`, which model assembly
computes as the runtime jar does (`DevModeLauncher.systemClassPath`: the core
deployment jars, the application's copy replacing one, then the
descriptor-marked parent-first runtime artifacts). Everything else the session
reads — the other model artifacts, the declared data — is staged per action
and named by the session's structure (below), so a change to it starts a new
session in the same JVM rather than a new runtime. The environment reaches the
runtime with each request. Bazel retains its ordinary per-target test
invalidation and caching.

## Switching between test targets

Each action publishes its workspace class directories as a new generation of
a dev session (`docs/dev-mode.md`), keyed by the module structure: the
canonical application model with module paths and test sources abstracted
away, together with the digests of the files the action stages.

Model assembly computes the structure identity and the session's dev modules
(`assemble-model --test-session-plan-output`, a `TestSessionPlan`) from the
model it assembles, the target's `test_classes` and the staged files' digests.
The action's `test-runtime` step reads that plan and resolves the modules in its
runfiles; only a bootstrap reads the application model, to build the new
session's `ApplicationModel`.

- Same structure as the active session: the runtime switches to the published
  generation through `RuntimeUpdatesProcessor`'s scan, the same
  `GenerationSwitch` hot reload dev mode uses, and runs the requested classes.
  The annotation records `session: hot-reload`.
- Different structure (a target adds or removes a local library): the runtime
  closes the active test mode and starts a new `CuratedApplication` in the same
  JVM for the new session. The annotation records `session: bootstrap`.
  Closing the `CuratedApplication` closes the Dev Services it started
  (`DevServicesRegistryBuildItem.closeOwnRunningServices`, a close task of
  `CuratedApplicationShutdownBuildItem`), and the next application has a new
  instance id (`ApplicationInstanceIdBuildStep`), so a bootstrap starts its
  registry-managed Dev Services again, even those flagged for Testcontainers
  reuse: `GenericContainer.stop` removes a container whatever its reuse flag.
  A Dev Service discovered in a Compose project
  (`quarkus.compose.devservices.reuse-project-for-tests`, with
  `stop-services=false`) is not the application's own, so it outlives the
  application and every bootstrap finds it running. Consumers keep the Dev
  Services their sessions share in such a project.

Upstream Quarkus runs a module's test suite as one test application: every test
class is in the module's one test source set. A suite of `quarkus_test` targets,
one per class, gets the same by giving each target every test library of the
suite in `deps` and naming the application under test in `test_application`:
the libraries all become the application's test sources (`assemble-model
--test-application`, as the dev target's continuous tests), each target selects
its own class through `test_classes`, and the targets share one module
structure, so the runtime one class leaves resident runs the next by hot
reload. Without `test_application`, `deps` must identify exactly one test
target.

Each action's session holds as its test classes only the test targets that
hold the action's own classes (`DevSession.selectTestClassOutputs`, run by model
assembly over `test_classes`; a bootstrap narrows the model to the plan's
`test-classes` modules with `DevSession.withTestClassOutputs`). Quarkus's test
discovery loads every
`@QuarkusTest` class of the test classes it is given and augments an
application for each test profile and test-resource group among them, before
it applies the run's class selection (`JunitTestRunner.discoverTestClasses`,
`FacadeClassLoader`). Given the whole suite, an action would augment one
application per profile of the suite and use one. The structure is unchanged:
the test classes are one directory however many test targets they come from.
Each test run still augments and starts its own classes' application, since
Quarkus closes a run's `FacadeClassLoader`, and the applications it made, when
the run ends.

A bootstrap's tests are test mode's first continuous-testing run, scoped to the
action's classes through `quarkus-internal.test.specific-selection`, the
property `quarkus:test -Dtest` sets. The runtime then pauses continuous testing
(`TestSupport.stop`, as the console's pause key does), so a generation switch
starts no background run, and hot-reload actions run their classes through
`TestSupport.runSpecificTestSynchronously`. The results are
written as JUnit XML to the action's `XML_OUTPUT_FILE`; a failed or empty run
fails the action, and the runtime keeps serving the next one. `fail_fast` is
not applied under `reuse_runtime`: Quarkus's test runner exposes no
cancellation for a synchronous run.

`reuse_runtime` requires `test_classes`; `test_packages` selection is rejected.

## Runtime files and process lifetime

`test_worker_launcher.sh.tpl` looks for the declared runtime key's runtime: its
bound worker socket and a recorded pid that still runs the runtime's jar, which
it checks without starting a JVM. A live compatible runtime is reused, and the
launcher's own JVMs (`test-runtime` and the request's `execute`) then run from
the JDK and worker staged in RAM, which the runtime key covers. Otherwise it kills
every other runtime's JVM (`SIGKILL`, by its recorded pid while that pid still
runs the runtime's jar) and starts a new JVM. A missing VM snapshot follows
this same cold-start path.

BuildBuddy mounts each action's inputs at `/workspace` as an ext4 image it
builds for that action, unmounts it afterwards, and recycles no VM whose
workspace is still busy, so the resident JVM must hold no file there. Everything
the runtimes copy out of the workspace lives in RAM: the first launcher in a
guest mounts a ramfs at `/tmp/rules-quarkus`, after terminating any runtime an
earlier launcher left in the directory the mount hides. Before each request, the
launcher's `test-runtime` command synchronizes `/tmp/rules-quarkus/runfiles`,
which outlives the runtimes, to the files the runtime reads: model assembly's
`.runtime-staged-file-digests.txt` (each file's runfiles path and Bazel input
digest: the JDK, the model artifacts that are no dev module, the jars of the
runtime's system class path, the worker and the declared test data) and the
session plan's dev modules, whose files' digests model assembly recorded in
`.dev-module-digests.txt`. A file whose digest differs from the one the
directory's `.staged-file-digests` record holds is copied, dereferencing
runfiles symlinks and keeping its mode and modification time, and a recorded
file no longer staged is deleted. A copy replaces the staged file's directory
entry, so a session generation still holding the old file keeps its inode.
Synchronization therefore copies only the files that changed. Of the core
deployment jars, only those on the runtime's system class path are staged: one
the application's own copy replaces is never read. Model assembly writes that
class path (`.runtime-class-path.txt`), and the runtime jar's `Class-Path` is
read from it. Each request hard-links its dev modules' staged files into a new
generation of the session under `/tmp/rules-quarkus/<runtime-key>/sessions`, on
the same ramfs, so neither a bootstrap nor a hot reload copies a class file the
guest already holds.
Replaced runtimes' directories and replaced sessions are deleted by the worker
jar's `delete-runtimes` and the runtime itself.

Every bulk file operation of this path (staging, listing the module trees,
copying and linking their files, deleting trees) runs through
`VirtualThreadFileOperations`: each directory and each file is a subtask of a
`StructuredTaskScope`, on a virtual thread of its own, with a JVM-wide
`Semaphore(32)` bounding the file system calls that run at once. A permit is
held for one call alone, never while a thread joins its subtasks. A directory's
subtask forks its entries in a scope of its own as soon as it has listed them;
a file's subtask creates the file's directory before copying it; a directory is
deleted once its own entries are gone. `StructuredTaskScope` is a preview API
in Java 25, so the Quarkifier and the guest worker are compiled with
`--enable-preview` and every JVM that runs them, the resident runtime's
included, is started with it.

This placement is required by BuildBuddy's Firecracker lifecycle: after an
action, it unmounts the workspace device before recycling the VM. A JVM with
mapped JDK libraries or open classpath files on that device prevents unmounting.
`preserve-workspace=true` preserves contents, but does not skip that unmount.
Invocation `04209f99-456b-4cd4-b979-b737920573d8` verified this with VFS disabled:
both separate test actions passed but recorded cold starts, and the guest log
reported `Failed to unmount workspace: device or resource busy`.

Consecutive test actions rarely run on the same executor: each reaches the
resident runtime by resuming a VM snapshot. Reuse-enabled tests therefore
default to `remote-snapshot-save-policy=always` and `snapshot-read-policy=newest`,
BuildBuddy's documented settings for resuming the most recent run. Under its
defaults a feature-branch run saves a snapshot only when none is available, so
every later action resumes the first snapshot and its runtime, whatever ran
since. Saving a snapshot after every action costs snapshot upload and download.
They also default to `runner-recycling-max-wait=5s`: the next test is queued as
soon as one finishes, while its executor still saves the snapshot, and the wait
gives that executor the scheduler's head start (capped by BuildBuddy's
`remote_execution.max_scheduling_delay`). A consumer that runs the test
through its own test rule, as a runner around a `manual` `quarkus_test`, sets
these on that rule's action itself.

A VM snapshot lineage is keyed by the action's platform properties and its
`runner-recycling-key`, and holds one resident runtime at a time. Tests of
different runtime keys that share a lineage replace each other's runtime; give
each group of tests that shares a runtime key its own `runner-recycling-key`.
A test that does not reuse the runtime never stops one either, so a lineage it
shares with reuse tests keeps their resident runtime in every snapshot it
saves: give it a lineage of its own too. Invocation
`e760bda6-41c0-4823-a4ae-46b93320e0b1` showed this: a packaged-application
integration test resumed a lineage whose snapshot still held a browser test's
runtime and Chromium, peaked at the VM's 13 GB, and its application did not
start.

Test code must hold JVM-wide state for the JVM, not for a class: test mode
loads each run's test classes in a new class loader, so a static field holds
state for one run only.

The test actions keep VFS disabled and workspace preservation enabled. Model
assembly workers also use VFS disabled, preserve workspace inputs, and clean
obsolete inputs with `clean-workspace-inputs=*`, allowing BuildBuddy to supply
the complete input-digest metadata.

The action's client (`GuestTestWorker`) sends its request, selection and
environment through the worker socket; the upstream `bazel_worker_java` handler
owns request execution and output capture in `TestModeRuntimeWorker`. Business
state must remain isolated by the tests.

## Evidence recorded for each action

Each executed test writes `runtime-reuse.txt` and
`TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR/runtime-reuse.part`. Bazel concatenates
the latter into the declared plain-text `test.outputs_manifest/ANNOTATIONS`
action output:

```text
runtime-reuse.txt
reused: true
result: reused
session: hot-reload
runtime identity: ...
```

A cold start records `reused: false`, `result: started` and
`session: bootstrap`. `reuse_runtime=False` uses the ordinary one-shot launcher
and records `result: reuse-disabled`. Cached test results describe their
original execution, not a fresh reuse decision.

The `quarkus_test_runtime_reuse_test` fixture runs four separate test targets'
launchers, each over its own library, through one runtime: a cold bootstrap, a
failing class and a second class as hot reloads, and a class with an added
library as a same-JVM bootstrap. It checks all classes ran in one JVM.
Cross-action verification requires uncached, independent REAPI test actions,
an uploaded `reused: true` annotation and matching runtime identities.

A test run under the SOCI container runtime (`docker_runtime.sh.tpl`) also
writes `soci.log`, the part of the SOCI snapshotter's log written during the
action. The snapshotter outlives the action in the recycled VM, so the runtime
records where the action's part begins before any image is pulled. Each layer
the action's containers mount logs `preparing filesystem mount` when it is
fetched on demand from the registry, and `preparing local filesystem` or
`layer size less than runtime min_layer_size` when it is downloaded whole.
The snapshotter runs at debug level, so the log also records the background
fetcher's spans. It does not log each file operation (`log_fuse_operations`):
with it, the SOCI-backed tests of invocation `6d16eafc` used two to eight times
the CPU they used in `598d445a`.
The snapshotter's background fetcher (`soci-snapshotter.toml`) fetches mounted
layers without its default 30 s pause after each mount or its default rate of
one 4 MiB span per 500 ms: a test runs alone in its VM, and a container's files
are local before it reads them only if the fetcher outpaces its startup. An
image published without a SOCI index is pulled whole by the snapshotter's
parallel-pull fallback (`experimental_parallel_pull_as_fallback`): concurrent
ranged GETs and parallel unpacking, rather than containerd's sequential pull.
These settings take effect when the snapshotter starts, on a VM without a
snapshot.

The container runtime, each registry image pull and the launcher time their
phases in the action's log, in UTC with milliseconds as the Quarkus log does:
the runtime's start or reuse, each pull's start and finish, the staging of the
runtime's runfiles, the preparation of the session and runtime jar, the JVM's
launch and readiness, and the request's end.

The resident runtime times each request's phases (`Quarkus test-mode runtime:
... took N ms`, each line with its phase's start time): a bootstrap's start of
test mode and first test run, and a hot reload's scan switching to the
published generation and its test run. The test run includes the test
application's augmentation, which Quarkus times itself (`Quarkus augmentation
completed in Nms`, at debug level outside production mode, so the runtime raises
`QuarkusAugmentor`'s log category), and its start, which ends at Quarkus's
`started in` line.

A reused request's part of the resident JVM's log is streamed into the
action's log. An action terminated at its timeout has the JVM print a thread
dump, and shows everything the JVM logged during the request.

## Verified cross-class reuse

Invocation `3b155384-fb89-4c1a-abb5-a2ac2ab7983f` ran three ERP test classes,
each its own `quarkus_test` over its own library, as separate uncached REAPI
actions on different executors, all with runtime identity `21b179e8…`:

- `BillToResourceTest` resumed a snapshot holding a runtime started by an
  earlier invocation (JVM pid 12030) and reached its classes by hot reload: 4
  tests passed.
- `ActiveCustomersApiTest` reused a runtime (JVM pid 12047, started
  `1793966689954`) and, its module structure differing, bootstrapped a new
  session in that JVM: 2 tests passed.
- `ChainResourceTest`'s first attempt ran on a VM without a snapshot, where
  SQL Server did not become healthy within the Compose wait. Its retry resumed
  the same JVM as `ActiveCustomersApiTest` (pid 12047, same start time),
  bootstrapped its session and passed.

With rclone staging and eight vCPUs, one JVM (pid 1180, started `1793990351295`,
runtime identity `2b2b6ef2…`) served three separate uncached actions:

- Invocation `2d387a30` started it cold for `RecentOrdersApiTest`: about 175 s
  from the launcher's first line, 54 s of it waiting for SQL Server.
- Invocation `157b3f82` ran `RecentOrdersApiTest` again on a resumed snapshot,
  by hot reload, in about 66 s: the Compose services were still running and
  Flyway found the schema current.
- Invocation `6114f512` ran `BillToResourceTest` on the next resumed snapshot,
  bootstrapping its own session in that JVM. Its concurrent
  `ChainResourceTest` found no snapshot to resume and started a runtime cold.

At repository scale, the full gate's invocation
`e7dead79-e7bd-4f56-8f7a-da39065c4710` ran 52 Quarkus test actions: 46 reused
the runtime of identity `21b179e8…`, across the ERP's test classes, and 6
started runtimes of other identities. A change to what the key covers (the
JDK, a flag, a system class path jar) gives a new identity that no
snapshot holds yet: in invocation `f4db1636-5056-4c52-9c58-5723259b74c2` the
gate's concurrent actions all resumed snapshots of the previous runtime before
any saved the new one, and all 99 started cold. Changes only to workspace
classes keep the identity.

With a lineage per suite, the next uncached gate after the lineages' first
snapshots, invocation `e760bda6-41c0-4823-a4ae-46b93320e0b1`, reused the
runtime in 78 of 89 Quarkus test actions: 54 of 55 for the service suite's
main identity and 22 of 22 for the browser suite's. The 6 service classes
whose extra external libraries give them another identity started cold, since
they share the service suite's lineage. A stopped runtime's JVM exits, and the
launcher waits for it before starting the next, so browser actions peaked at
6 to 9 GB of the VM's 12 GB.

A class disabled as a whole is reported as one skipped test case of its class,
and its action passes, as JUnit's console launcher passes it. A test whose
application fails to boot reaches no test class (Quarkus reports "No tests
found"), so its action fails; the cause is in the streamed runtime log.
