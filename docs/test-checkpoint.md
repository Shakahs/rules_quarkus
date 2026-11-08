# Quarkus test checkpoints

A `quarkus_test` runs its classes through JUnit Platform, on quarkus-junit's ordinary
`@QuarkusTest` path, in one JUnit execution per JVM. Starting that JVM costs most of a test
action's time, and that cost is the same for every test of one suite: the JVM itself, quarkus-junit
augmenting an application for each test profile and test resource, starting the application, and
warming the JVM's code. A `quarkus_test_checkpoint` pays it once. A Bazel action runs the suite's
warm-up class, then checkpoints the JVM with the JDK's Warp engine (CRaC, `-XX:CRaCEngine=warp`)
while the warm-up class's application is still running. The output is a directory holding the
image's `core.img` zstd-compressed, its `engine` file and the JVM's runtime directory as is. Each
test that names the checkpoint decompresses `core.img` from its inputs, puts the runtime directory
back at its path, restores the JVM, and runs its own class in the running application.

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
application of the suite, starts the warm-up class's application, writes the image and compresses
it, once for every class of the suite.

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
   flags, `-XX:CRaCEngine=warp -XX:CRaCCheckpointTo=/tmp/rules-quarkus/checkpoint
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
     Quarkus's CRaC support (`-Dquarkus.package.jar.crac.enabled=true`) stops the Vert.x HTTP
     server before the checkpoint and starts it again after the restore.
   - Warp writes the image (`core.img`, `engine`) and stops the JVM.
5. writes into the action's output directory:
   - `core.img` as `core.img.zst` (zstd level 3, a compression thread per online CPU, from
     bazel_lib's zstd toolchain), and `engine` as is. The image is written on the VM's scratch disk
     first: a Firecracker action's workspace disk, where Bazel outputs go, holds its inputs and
     about 2 GB besides, less than the image;
   - `runtime/`, the runtime directory as is. It holds the files Quarkus and its libraries wrote
     before the checkpoint, which the restored JVM still has open or mapped: brotli4j's native
     library, which it copies out of its jar into the JVM's temporary directory and loads from
     there, Quarkus's log file, Narayana's object store and the extracted webjars;
   - `services/<service>`, the data directory of each service the `dev_services` name in
     `checkpointed_service_data`. The application's startup wrote it before the checkpoint, for
     example the databases its Flyway migrations and Hibernate schema updates changed. The launcher
     stops those services (`docker compose stop`) and copies each directory out of its stopped
     container (`docker compose cp`).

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
   a recycled VM still runs, with their anonymous volumes. It copies each `services/<service>` to
   `/tmp/rules-quarkus/services/<service>` and makes it writable, because the service writes to it
   and the checkpoint is read-only in the action's inputs. It then adds the `quarkus_dev_services`
   target's generated Compose file, which bind-mounts each copy at the service's data directory, to
   `compose up`. The restored application therefore finds the data it left in the checkpoint
   action;
2. decompresses `core.img.zst` from its inputs into `/tmp/rules-quarkus/checkpoint/core.img` and
   links `engine` there: Warp memory-maps `core.img` on restore, so it is a regular file. It copies
   `runtime/` to `/tmp/rules-quarkus/runtime`, where Warp reopens the files the JVM had open or
   mapped, and where the restored JVM goes on writing;
3. exports its class selection (`QUARKUS_TEST_SELECTION`), reports directory
   (`QUARKUS_TEST_REPORTS_DIR`), `QUARKUS_TEST_FAIL_FAST` and `QUARKUS_TEST_FAIL_IF_NO_TESTS`;
4. starts the JDK with `-XX:CRaCRestoreFrom=/tmp/rules-quarkus/checkpoint`. The JDK updates
   `System.getenv()` on restore, so the restored JVM reads the action's environment.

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
Nothing the action writes reaches its inputs.

A `quarkus_test` without a checkpoint starts the same JVM directly (`TestJvmEntryPoint run`).

## Dev Services

A `quarkus_test`'s `dev_services` names a `quarkus_dev_services`: the container images its
services start, each by the variable the Compose file and the application's configuration read,
and the Compose project they run in. The rule writes one script (`dev_services.sh.tpl`), which
every launcher sources:

- The test launchers call `start_dev_services` before the JVM starts. On a machine that already
  runs a Docker daemon without the SOCI snapshotter, a developer's, it uses that daemon. Otherwise
  it starts the guest's SOCI Docker runtime. It then exports each image variable as
  `<image_repository>@<digest>` and the project's name as `RULES_QUARKUS_COMPOSE_PROJECT` (the
  prefix, then 16 hex digits of each of the project's images' digests). Last, it runs
  `docker compose --project-name ... --profile ... up --detach --wait`, so every service is running
  before the JVM starts.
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
| `/tmp/rules-quarkus/services` | a restoring test's writable copies of the checkpointed services' data, bind-mounted into their containers |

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
