# Quarkus test checkpoints

A `quarkus_test` runs its classes through JUnit Platform, on quarkus-junit's ordinary
`@QuarkusTest` path, in one JUnit `LauncherSession` per JVM. Starting that JVM — the JVM itself,
and quarkus-junit augmenting an application for each test profile and test resource — costs most
of a test action's time, and is the same for every test of one suite. A `quarkus_test_checkpoint`
pays it once: a Bazel action opens the session, discovers every class of the suite, which augments
their applications, and checkpoints the JVM with the JDK's Warp engine (CRaC,
`-XX:CRaCEngine=warp`). Its output is one zstd-compressed file. Each test that names the checkpoint
reads that file from its inputs, restores the JVM and runs its own classes in the session, with no
augmentation.

## The suite's test classes

Quarkus's test bootstrap reads a suite's test classes from one directory. A
`quarkus_test_classes_directory` merges the class directories of the suite's test libraries into
one, `<name>.quarkus-classes` (bazel_lib's `copy_to_directory`, which fails when two libraries hold
the same file). Every test of the suite and its checkpoint name it as `test_classes_directory`, so
the directory is at the same path in each of them; it replaces the test libraries' jars on the
test's class path. `-DTEST_TO_MAIN_MAPPINGS=.quarkus-classes:.quarkus-classes` tells
`PathTestHelper` that it is a test classes directory.

## The checkpoint action

`quarkus_test_checkpoint(test = ...)` runs the named `quarkus_test`'s launcher as a build action,
with `QUARKUS_TEST_CHECKPOINT_FILE` naming its output, `<name>.tar.zst`. The launcher:

1. writes the test JVM's application model and arguments (the Quarkifier's `test-runtime` step,
   below);
2. starts `TestJvmEntryPoint checkpoint <the suite's classes>` with the test's JVM flags and
   `-XX:CRaCEngine=warp -XX:CRaCCheckpointTo=/tmp/rules-quarkus/checkpoint -XX:CPUFeatures=generic`;
3. the JVM opens a `LauncherSession` and discovers the suite's classes. quarkus-junit's
   `FacadeClassLoader` loads each `@QuarkusTest` class in an application it augments for that
   class's profile and test resources, one per distinct key, and keeps them for the session. The
   JVM then calls `org.crac.Core.checkpointRestore()` with the session open;
4. writes the image and the runtime directory as one tar, zstd level 3 compressed on a thread per
   online CPU (bsdtar from `tar.bzl`'s target toolchain,
   `--options zstd:compression-level=3,zstd:threads=0`), its output.

Generic CPU features let a test action on another executor's CPU restore the image. The JDK's
resource policies (`test_runtime_resource_policies.yaml`) leave the files below
`/tmp/rules-quarkus` open across the checkpoint and close sockets.

`tools/quarkus/defs.bzl`'s `quarkus_test_classes` declares one test classes directory and one
checkpoint per suite, over a `quarkus_test` holding every class of the suite, and gives every
class's test both.

## The restoring test

A `quarkus_test` with `checkpoint` set reads the archive from its inputs into
`/tmp/rules-quarkus`, exports the action's class selection (`QUARKUS_TEST_SELECTION`) and reports
directory (`QUARKUS_TEST_REPORTS_DIR`), and starts the JDK with
`-XX:CRaCRestoreFrom=/tmp/rules-quarkus/checkpoint`. The JDK updates `System.getenv()` on restore,
so the restored JVM reads the action's environment. It executes the selected classes in the open
session — their applications are already augmented — writes their JUnit XML and exits with their
result. Nothing the action writes reaches its inputs.

A `quarkus_test` without a checkpoint starts the same JVM directly (`TestJvmEntryPoint run`).

## Dev Services

Quarkus discovers and starts a Compose project's services while it augments, and the augmented
application keeps the addresses it found. Those must be the same in every VM restoring the
checkpoint, so the Compose services' host ports are pinned. Dev mode and the tests therefore cannot
run the Compose project on one host at once.

## Fixed paths

The engine reopens the files the JVM held at the paths it opened them by, so the test JVM reads
everything at the same paths in the checkpoint action and in every restoring action:

| Path | Holds |
| --- | --- |
| `/tmp/rules-quarkus` | a ramfs holding everything below |
| `/tmp/rules-quarkus/runfiles` | the action's runfiles, bind-mounted |
| `/tmp/rules-quarkus/runtime` | the application model, the JVM's argument file, its temporary directory, and its working directory, `project` |
| `/tmp/rules-quarkus/checkpoint` | the JDK's checkpoint image |
| `/tmp/rules-quarkus/tmp` | the JVM's `TEST_TMPDIR` |
| `/tmp/rules-quarkus/outputs` | the JVM's `TEST_UNDECLARED_OUTPUTS_DIR` |
| `/tmp/rules-quarkus/test-jvm.log` | the JVM's output, printed into the test log |

## The test JVM's model and arguments

The Quarkifier's `test-runtime` step reads the action's TEST model and writes:

- `application-model.json`, every artifact at its path below the mounted runfiles: the external
  jars, and the dev modules — the application's and every reloadable workspace dependency's class
  directories, and the workspace artifacts only the tests reach — which are read there, not
  copied. Every test library's classes are the suite's test classes directory;
- `test-jvm-arguments`, the JVM's argument file:
  `-Dquarkus-internal-test.serialized-app-model.path` naming the model, which Quarkus's test
  bootstrap loads instead of resolving one (`BootstrapAppModelFactory`), and `-cp`, the test's
  runtime class path below the mounted runfiles followed by `@rules_quarkus//testing:test_jvm_entry_point`;
- `project`, the JVM's working directory, whose `target` Quarkus writes below.

## Invalidation

Bazel owns it. The checkpoint is an action output keyed by its inputs: the suite's test libraries,
the application, the JDK, the JVM flags and the launcher. A change to any of them builds a new
checkpoint, and every test restoring it reruns.
