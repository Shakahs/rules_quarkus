# Quarkus test checkpoints

A `quarkus_test` runs its classes through JUnit Platform, on quarkus-junit's ordinary
`@QuarkusTest` path, in one JUnit execution per JVM. Starting that JVM costs most of a test
action's time, and that cost is the same for every test of one suite: the JVM itself, quarkus-junit
augmenting an application for each test profile and test resource, starting the application, and
warming the JVM's code. A `quarkus_test_checkpoint` pays it once. A Bazel action runs the suite's
warm-up class, then checkpoints the JVM with the JDK's Warp engine (CRaC, `-XX:CRaCEngine=warp`)
while the warm-up class's application is still running. The output is a directory holding the
image in an LZ4-compressed SquashFS filesystem (`image.squashfs`) and the JVM's runtime directory as is.
Each test that names the checkpoint puts the runtime directory back at its path, restores the JVM
directly from the mounted compressed input, and runs its own class in the running application.

## Declaring it

The package declares each suite's checkpoint and names it in every test that restores it. In
`web/jvm/BUILD.bazel`:

```starlark
SERVICE_TEST_WARM_UP_CLASS = "my.groupId.api.customer.ActiveCustomersApiTest"

quarkus_test_checkpoint(
    name = "service_test_checkpoint",
    testonly = True,
    exec_properties = APP_TEST_CHECKPOINT_EXEC_PROPERTIES,
    test = ":service_test_checkpoint_test",
    warm_up_test_class = SERVICE_TEST_WARM_UP_CLASS,
)

quarkus_test_classes(
    name = "service_test",
    checkpoint = ":service_test_checkpoint",
    checkpoint_warm_up_class = SERVICE_TEST_WARM_UP_CLASS,
    ...
)
```

`tools/quarkus/defs.bzl`'s `quarkus_test_classes` declares `<suite>_checkpoint_test`. That is a
manual `quarkus_test` over every class of the suite, and it is the checkpoint's `test`. The macro passes `checkpoint`
to every class's `quarkus_test` except the warm-up class's, which starts its own JVM. Each class's
test therefore depends on the checkpoint action through the attribute the package names.

The checkpoint is a build action, so it takes the test VM's `exec_properties` without their
`test.` prefix (`checkpoint_exec_properties`). `web/jvm` gives it 16 vCPUs and 32 GB of memory,
and its JVM `-Xmx30g -XX:CRaCMaxHeapSizeBeforeCheckpoint=8g`. The JVM uses 8 GB until the checkpoint.
A restored JVM's limit is the larger of 8 GB and its machine's ergonomic heap size, up to 30 GB
(G1's `after_restore` in the CRaC JDK) (`checkpoint_jvm_flags`, after the suite's `jvm_flags`; every restoring test
restores that heap): it augments every
application of the suite, starts the warm-up class's application and writes the image, once for
every class of the suite.

Warp writes the uncompressed image on the executor's scratch disk. The launcher uses upstream
`mksquashfs -comp lz4` to package its files into the declared output. Only the
compressed image, runtime directory and services' data need to fit on the action's workspace disk.
The capture test's `checkpoint_mksquashfs` attribute declares the executable and its runfiles;
this repository obtains it from `bazel_linux_packages`. Restoring tests do not need a compression
tool: the kernel decompresses file blocks as Warp reads or memory-maps them. They do not hash,
extract or copy the checkpoint image before restoring it.

Choose as the warm-up class a short class that uses the test profile and test resources most of
the suite's classes use. Those classes then run in the application it started.

## The suite's test classes

Quarkus's test bootstrap reads a suite's test classes from one directory. A
`quarkus_test_classes_directory` merges the class directories of the suite's test libraries into
one, `<name>.quarkus-classes` (bazel_lib's `copy_to_directory`, which fails when two libraries hold
the same file). Every test of the suite and its checkpoint name it as `test_classes_directory`, so
the directory is at the same path in each of them. It replaces the test libraries' jars on the
test's class path. `-DTEST_TO_MAIN_MAPPINGS=.quarkus-classes:.quarkus-classes` tells
`PathTestHelper` that it is a test classes directory.

## Why the checkpoint runs inside one execution of the whole suite

quarkus-junit keeps a started application in the root `ExtensionContext` store of one JUnit
execution, and closes it when the execution ends. The execution's classes are fixed when it starts.
So a restored test can only run its class in the warm-up class's application if the checkpoint was
taken inside an execution that already holds that class. The checkpoint action cannot know which
class a test action will select, so its execution holds every class of the suite.

## The checkpoint action

`quarkus_test_checkpoint(test = ...)` runs the named test's launcher as a build action. It sets
`QUARKUS_TEST_CHECKPOINT_DIR` (its output directory, `<name>.checkpoint`), `QUARKUS_TEST_WARM_UP_CLASS` and
`QUARKUS_TEST_CHECKPOINT_TIMEOUT_SECONDS`, and uses `use_default_shell_env` so the launcher finds
the container CLI the Dev Services need. The launcher:

1. starts the test's `dev_services` (below);
2. writes the test JVM's application model and arguments (the Quarkifier's `test-runtime` step,
   below);
3. starts `TestJvmEntryPoint checkpoint <warm-up class> <the suite's classes>` with the test's JVM
   flags, `-XX:CRaCEngine=warp -XX:CRaCCheckpointTo=<scratch directory>/image
   -XX:CPUFeatures=generic`, the resource policies, and
   `-Djunit.quarkus.orderer.secondary-orderer=...WarmUpClassOrderer`;
4. inside one JUnit execution:
   - `WarmUpClassOrderer` orders the warm-up class first. quarkus-junit's
     `QuarkusTestProfileAwareClassOrderer` cannot be replaced, but it applies its secondary orderer
     before it groups classes by application.
   - JUnit Jupiter auto-detects `WarmUpCheckpointCondition`
     (`junit.jupiter.extensions.autodetection.include`, in this execution alone).
   - The warm-up class runs, which starts its application.
   - When the next class is evaluated, the condition calls `org.crac.Core.checkpointRestore()`.
     Just before, a JVM given `-XX:NativeMemoryTracking` prints its native memory summary
     (`VM.native_memory summary`): the checkpoint ends the JVM without running its exit.
     Quarkus's CRaC support (`-Dquarkus.package.jar.crac.enabled=true`) stops the Vert.x HTTP
     server before the checkpoint and starts it again after the restore.
   - Warp writes the image (`core.img`, `engine`) onto executor scratch and stops
     the JVM.
5. stops the checkpointed services (`docker compose stop --timeout 120`), logs each container's
   exit code, OOM status, stop signal, timestamps and shutdown output, then saves their data.
   Every container must have exited with code zero, without an OOM or runtime error. A failed
   shutdown, including a forced kill after the stop timeout, fails capture before any data is copied.
6. writes `image.squashfs` with LZ4 compression and removes the uncompressed capture from scratch.

The suite's `augmentation_inputs` output group holds its JARs, canonical application class
directories, merged test classes, Quarkifier and test entry point in one LZ4 SquashFS. The suite's
checkpoint test builds it with the declared `augmentation_mksquashfs` executable; the other tests
name that same image through `augmentation_inputs`. These packed files are not also declared as
individual test runfiles. The JDK, test data and small model/path manifests remain ordinary inputs.

The launcher mounts the image read-only at `/tmp/rules-quarkus/augmentation-inputs` before preparing
or restoring the JVM. `TestRuntimeSession` uses its existing artifact-path and classpath mapping to
read from that mount. The kernel decompresses reads in place; tests neither extract nor hash the
image. The model, project and generated augmentation files remain writable in the separate runtime
directory. The mount stays available until the JVM exits, including checkpoint restoration, and
is unmounted before the executor recycles the VM.

The JVM writes its runtime directly into the output directory. Service data is captured after
the services stop.

- `runtime/` is bind-mounted at `/tmp/rules-quarkus/runtime` before the JVM's application model
  is written, so it is the JVM's runtime directory. It holds the files Quarkus and its libraries
  wrote before the checkpoint, which the restored JVM still has open or mapped: brotli4j's native
  library, which it copies out of its jar into the JVM's temporary directory and loads from there,
  Quarkus's log file, Narayana's object store, the extracted webjars and Playwright's driver.
- `services/<service>` is the data directory of each service the `dev_services` name in
  `checkpointed_service_data`, which the application's startup wrote, for example the databases its
  Flyway migrations and Hibernate schema updates changed. The `quarkus_dev_services` target's
  `prebaked_service_data` names declared Bazel directories. The generated Compose file bind-mounts
  these inputs directly at the services' data paths, overriding image-declared volumes without
  Docker populating a volume. Once the services stop, the launcher saves their modified
  directories into `services/<service>` in the checkpoint output. Restoring tests bind-mount that
  output from their own inputs. Firecracker gives each action its own input disk, so database
  writes do not change cached inputs. These writable input mounts are intended for REAPI tests.

Generic CPU features let a test action on another executor's CPU restore the image.

### Failure

The action fails, and produces no checkpoint, when:

- **The warm-up class does not pass.** `RestoredRunListener` records any test or container of the
  warm-up class that does not succeed. `TestJvmCheckpoint` then refuses to checkpoint, disables
  every later class, and the entry point prints the failure and exits 1. A checkpoint is never
  taken of an application in an unknown state.
- **The checkpoint fails.** For example, a file descriptor the resource policies do not cover. The
  failure is printed with `-Djdk.crac.collect-fd-stacktraces=true` stacks. The checkpoint is not
  retried, every later class is disabled, and the JVM exits 1.
- **The suite has no class after the warm-up class.** The JVM never checkpoints and exits 1.
- **The deadline passes.** Bazel gives a build action no timeout, so the launcher sends itself TERM
  after `timeout_seconds` (default 420), as a test action past its timeout is sent TERM, and prints
  the JVM's threads and log. The deadline's watchdog holds none of the action's output open, and
  takes its `sleep` down with it when the launcher ends it: the executor waits for the action's
  output to close.

The JVM writes its output to `/tmp/rules-quarkus/test-jvm.log`, which the checkpoint holds open.
The launcher streams that log into the action's output while the JVM runs (`tail -F`, which stops
when the JVM exits). An action killed at its timeout therefore keeps everything the JVM logged
until then, including on a Firecracker executor, which kills a timed-out action without signalling
it.

The launcher also fails the action whenever the JVM exits without writing an image.

A test action has Bazel's test timeout (`TEST_TIMEOUT`), which a Firecracker executor enforces by
killing the action, again without a signal. Fifteen seconds before it, the launcher sends itself the
same TERM: the JVM prints its threads into its log, which reaches the action's output, and is
killed.

### What the checkpoint holds open

The JDK checkpoints only the file descriptors it opened itself. `test_runtime_resource_policies.yaml`
(`jdk.crac.resource-policies`):

- leaves the files below `/tmp/rules-quarkus` open across the checkpoint. The restored JVM reopens
  them at the same paths, which hold the same content in the restoring action;
- leaves the files Quarkus opened by a path relative to its working directory open across the
  checkpoint: `target/**`, such as `target/quarkus.log`;
- closes every socket.

Native descriptors would fail the checkpoint. Netty's native epoll transport opens event loops and
sockets outside the JDK, so the test JVM runs Netty on Java NIO: `-Dio.netty.transport.noNative=true`,
and `-Dio.grpc.netty.shaded.io.netty.transport.noNative=true` for gRPC's relocated copy (the
shading relocates the property name too).

Closed sockets include any JDBC connection the application holds. A pool's validation does not
find every closed connection: the Microsoft SQL Server driver's XA connection holds a second,
internal control connection, which a borrow validation's query does not use. So the application's
test datasources keep no connections
(`%test.quarkus.datasource."<name>".jdbc.pooling-enabled=false`, Agroal's pool-less
implementation), and the restored application opens new ones.

## The restoring test

A `quarkus_test` with `checkpoint` set:

1. starts its `dev_services` with the checkpoint's service data. It removes the checkpointed services
   a recycled VM still runs, stopping them at once, with their anonymous volumes. It then adds the `quarkus_dev_services`
   target's generated Compose file, which bind-mounts each `services/<service>` in the action's
   inputs at the service's data directory, to `compose up`. The service writes to it in place: a
   Firecracker action's inputs are a disk image the executor builds for the action, so nothing
   written there reaches the cache. The restored application therefore finds the data it left in
   the checkpoint action. `compose up --wait` returns once a service without a healthcheck runs,
   and the restored application would connect at once, where a starting one waits. The launcher
   starts Docker and Compose concurrently with checkpoint mounting and JVM restoration, and waits for each service's
   `io.quarkus.devservices.compose.wait_for.logs` line, which a whole line of its log matches,
   as Quarkus does. The matching line is retained with its database timestamp. Only then does it
   signal the restoring JVM through a named pipe and log that the signal was written;
2. bind-mounts `runtime/` in its inputs at `/tmp/rules-quarkus/runtime`, where Warp reopens the
   files the JVM had open or mapped, and where the restored JVM goes on writing. As with the
   services' data, nothing written there reaches the cache;
3. exports its class selection (`QUARKUS_TEST_SELECTION`), reports directory
   (`QUARKUS_TEST_REPORTS_DIR`), `QUARKUS_TEST_FAIL_FAST` and `QUARKUS_TEST_FAIL_IF_NO_TESTS`;
4. loop-mounts the declared `image.squashfs` input read-only at
   `/tmp/rules-quarkus/checkpoint-image` without hashing or extracting it;
5. starts the JDK with `-XX:CRaCRestoreFrom=/tmp/rules-quarkus/checkpoint-image`, from which Warp
   memory-maps `core.img`. The kernel transparently decompresses file pages on access and caches
   them in its page cache. The checkpoint mount remains available until the JVM exits. The JDK
   updates `System.getenv()` on restore, so the restored JVM reads the action's environment.

`TestJvmEntryPoint` registers `DevServiceRestoreReadiness` with the global CRaC context before
starting Quarkus or its test resources. CRaC invokes `afterRestore` in registration order, so this
hook waits for the launcher's readiness signal before Quarkus's HTTP server and subsequent
application restore callbacks resume. It logs when the wait starts and its elapsed milliseconds
when readiness arrives. This measures the remaining readiness delay after the JVM has restored,
while Docker startup and database startup have run concurrently with image
mounting and restoration.
The pipe is created afresh in each test action; no pipe descriptor is checkpointed or inherited
by the restoring JVM. The launcher retains the pipe until JVM exit, so an early readiness signal
is kept for a JVM still restoring. A service startup failure terminates the waiting JVM.

This orders CRaC callbacks; ordinary checkpointed background threads can run before the
callbacks finish. Components using Dev Services on those threads must suspend their work in
`beforeCheckpoint` and resume it in their own `afterRestore`, using the component's lifecycle
API. Services intentionally disabled by a test profile do not need restoration hooks.
A readiness wait cannot repair a checkpointed network client whose transport
does not support restoration; that client must close and recreate its transport through its
own lifecycle integration.

The JUnit execution then goes on. `WarmUpCheckpointCondition` enables the selected classes and
disables the rest. A selected class with the warm-up class's profile and resources runs in the
running application. Any other class has quarkus-junit restart its application, as in an ordinary
run.

`RestoredRunListener` reports the execution as the restoring action ran it:

- the listeners see the execution's start, its engines, and only class events after the restore;
- unselected classes are reported skipped (`Not selected by this test action`);
- the warm-up class is reported skipped (`Ran in the test checkpoint action, before the
  checkpoint`), because JUnit's XML report would otherwise list it as a test with no outcome.

The JVM writes the JUnit XML, prints the summary, and exits with the selected classes' result.
The launcher waits for that process to exit, then cleanly stops SQL Server and MySQL using the
same shutdown verification as checkpoint capture, and stops the remaining Compose containers.
After the JVM exits it unmounts the checkpoint image; after container shutdown it unmounts the
runtime and runfiles. Running containers must not retain workspace
bind mounts: BuildBuddy refuses to recycle a VM while its workspace device remains busy.
The launcher stops Docker and containerd and unmounts their prepared input filesystems too.
No extracted checkpoint cache is retained. Teardown failure fails the action.
Nothing the action writes reaches its inputs.

A `quarkus_test` without a checkpoint starts the same JVM directly (`TestJvmEntryPoint run`).

## Dev Services

A `quarkus_test`'s `dev_services` names a `quarkus_dev_services`: the container images its
services start, each by the variable the Compose file and the application's configuration read,
and the Compose project they run in. The rule writes one script (`dev_services.sh.tpl`), which
every launcher sources:

- The test launchers call `start_dev_services` before a new JVM starts, or concurrently with a
  JVM restoring a checkpoint, whose first application restore hook waits for readiness. A
  configured container store is bind-mounted directly from workspace inputs and opened by
  containerd's overlayfs snapshotter. It then exports each image variable as
  `<image_repository>@<digest>` and the project's name as `RULES_QUARKUS_COMPOSE_PROJECT` (the
  prefix, then 16 hex digits of each of the project's images' digests). Last, it runs
  `docker compose --project-name ... --profile ... up --detach --wait`, so every service is running
  before application startup or application restore callbacks resume.
- `quarkus_app`'s dev launcher calls `export_dev_service_variables`, which exports the same
  variables. Dev mode's own Dev Services start their containers, and its continuous tests find the
  tests' project by its name.

Quarkus discovers and starts a Compose project's services while it augments, and the running
application keeps the addresses it found. Those addresses must be the same in every VM restoring
the checkpoint, so the Compose services' host ports are pinned. Dev mode and the tests therefore
cannot run the Compose project on one host at the same time. A Dev Service the warm-up class's
application starts itself, such as a Testcontainers container, must still be reachable in the
restoring VM at the address the application recorded.

## Fixed paths

`quarkus_dev_services.container_store` can name a Bazel-prepared zstd-compressed SquashFS image.
The launcher loop-mounts it read-only from the action's inputs at
`/var/lib/quarkus-container-images`. The guest kernel transparently decompresses file blocks
when containers read them. `container_store_metadata` supplies the corresponding ext4 image,
mounted directly at `/var/lib/containerd`, holding containerd's databases and writable container
snapshots. Its committed snapshots' `fs` directories are symlinks into the SquashFS mount.
Containerd's standard overlayfs snapshotter follows these lower-directory paths while creating
upper and work directories on ext4. Linux does not allow an OverlayFS upper directory to reside
on another OverlayFS filesystem.
Rules_img prepares the images independently with zstd layers; the store action registers and
unpacks them once, then upstream `mksquashfs` writes the compressed filesystem as a declared
output. Containerd reads it directly during tests without unpacking it.
Preparation prunes the compressed layer blobs with containerd's native synchronous garbage
collection, so the test inputs retain only the snapshots and image metadata.
The filesystems preserve snapshot symlinks, ownership, modes and extended attributes that a
Bazel directory output cannot transport. Rules_img writes the metadata ext4 image in a normal
remote action after the Firecracker preparation action closes containerd and archives its
metadata, without including the compressed snapshots a second time.
Compose starts with `--pull never`; tests using this store do not contact ECR or copy compressed
image layers. Shutdown stops the containers and both daemons before releasing the store mount,
so it does not prevent VM recycling.

The engine reopens the files the JVM held at the paths it opened them by. So the test JVM reads
everything at the same paths in the checkpoint action and in every restoring action:

| Path | Holds |
| --- | --- |
| `/tmp/rules-quarkus/runfiles` | the action's runfiles, bind-mounted |
| `/tmp/rules-quarkus/runtime` | the application model, the JVM's argument file, its temporary directory, and its working directory, `project` |
| `/tmp/rules-quarkus/reports` | the JVM's JUnit XML reports |
| `/tmp/rules-quarkus/tmp` | the JVM's `TEST_TMPDIR` |
| `/tmp/rules-quarkus/outputs` | the JVM's `TEST_UNDECLARED_OUTPUTS_DIR` |
| `/tmp/rules-quarkus/test-jvm.log` | the JVM's output, streamed into the action's output |
The launcher exports the JVM's `TEST_WORKSPACE`, so the checkpoint action, which Bazel gives no test
environment, resolves runfiles as a test does.

## The test JVM's model and arguments

The Quarkifier's `test-runtime` step reads the action's TEST model and writes:

- `application-model.json`, which places every artifact at its path below the mounted runfiles:
  - the external jars;
  - the dev modules: the class directories of the application and of every reloadable workspace
    dependency, and the workspace artifacts only the tests reach. These are read in place, not
    copied;
  - every test library's classes, as the suite's test classes directory;
- `test-jvm-arguments`, the JVM's argument file:
  - `-Dquarkus-internal-test.serialized-app-model.path`, naming the model, which Quarkus's test
    bootstrap loads instead of resolving one (`BootstrapAppModelFactory`);
  - `-cp`, the test's runtime class path below the mounted runfiles, followed by
    `@rules_quarkus//testing:test_jvm_entry_point`;
- `project`, the JVM's working directory, whose `target` Quarkus writes below.

## Invalidation

Bazel owns it. The checkpoint is an action output keyed by its inputs: the suite's test libraries,
the application, the JDK, the JVM flags, the warm-up class and the launcher. A change to any of
them builds a new checkpoint, and every test restoring it reruns.
