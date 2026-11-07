# Quarkus test checkpoints

A `quarkus_test` runs its classes in Quarkus test mode (`quarkus:test`), the JVM upstream's
continuous testing runs in. Starting that JVM — the JVM itself, test mode's augmentation and its
warm-up — costs most of a test action's time, and is the same for every test of one suite. A
`quarkus_test_checkpoint` pays it once: a Bazel action starts test mode, lets it go idle and
checkpoints the JVM with the JDK's Warp engine (CRaC, `-XX:CRaCEngine=warp`). Its output is one
zstd-compressed file. Each test that names the checkpoint reads that file from its inputs, restores
the idle JVM and runs its own classes on demand.

## The checkpoint action

`quarkus_test_checkpoint(test = ...)` runs the named `quarkus_test`'s launcher as a build action,
with `QUARKUS_TEST_CHECKPOINT_FILE` naming its output, `<name>.tar.zst`. The launcher:

1. prepares the test-mode session (the Quarkifier's `test-runtime` step, below);
2. starts `TestModeRuntimeMain checkpoint` with the runtime's JVM flags and
   `-XX:CRaCEngine=warp -XX:CRaCCheckpointTo=/tmp/rules-quarkus/checkpoint -XX:CPUFeatures=generic`,
   with the test classes directory empty;
3. the JVM starts test mode with a first run that selects no test class, pauses continuous testing
   (`TestSupport.stop`) and calls `org.crac.Core.checkpointRestore()`, so the image holds test mode
   started and idle;
4. writes the image and the runtime directory — the session's serialized model and context and
   the jar the JVM starts from — as one zstd-compressed tar (bsdtar from `tar.bzl`'s target
   toolchain), its output.

Generic CPU features let a test action on another executor's CPU restore the image. The JDK's
resource policies (`test_runtime_resource_policies.yaml`) leave the files below
`/tmp/rules-quarkus` open across the checkpoint and close sockets.

`tools/quarkus/defs.bzl`'s `quarkus_test_classes` declares one checkpoint per suite, over a
`quarkus_test` holding every class of the suite, and gives every class's test that checkpoint.

## The restoring test

A `quarkus_test` with `checkpoint` set reads the archive from its inputs into
`/tmp/rules-quarkus` and bind-mounts its own test library's class directory at the test classes
directory: `test_class_library`, or its only dep. Quarkus's discovery indexes that directory on
each run and augments an application for every test profile and test resource among the
`@QuarkusTest` classes it finds, before it applies the class selection
(`JunitTestRunner.discoverTestClasses`, `FacadeClassLoader`), so it finds only this test's classes
and augments only the applications they use. The launcher exports the action's class selection
(`QUARKUS_TEST_SELECTION`) and reports directory (`QUARKUS_TEST_REPORTS_DIR`), and starts the JDK
with `-XX:CRaCRestoreFrom=/tmp/rules-quarkus/checkpoint`. The JDK updates `System.getenv()` on
restore, so the restored JVM reads the action's environment; it runs the selected classes with
`runSpecificTestSynchronously`, writes their JUnit XML and exits with their result. Nothing the
action writes reaches its inputs.

A `quarkus_test` without a checkpoint starts the same JVM directly (`TestModeRuntimeMain run`), with
its classes as test mode's first run and its test library mounted the same way.

## Fixed paths

The engine reopens the files the JVM held at the paths it opened them by, so the test JVM reads
everything at the same paths in the checkpoint action and in every restoring action:

| Path | Holds |
| --- | --- |
| `/tmp/rules-quarkus` | a ramfs holding everything below |
| `/tmp/rules-quarkus/runfiles` | the action's runfiles, bind-mounted |
| `/tmp/rules-quarkus/runtime` | the session, the jar the JVM starts from, and its working directory |
| `/tmp/rules-quarkus/checkpoint` | the JDK's checkpoint image |
| `/tmp/rules-quarkus/test-classes` | the tests' classes: empty in the checkpoint action, the test library's class directory, bind-mounted, in a test action |
| `/tmp/rules-quarkus/tmp` | the JVM's `TEST_TMPDIR` |
| `/tmp/rules-quarkus/outputs` | the JVM's `TEST_UNDECLARED_OUTPUTS_DIR` |
| `/tmp/rules-quarkus/test-jvm.log` | the JVM's output, printed into the test log |

## The session

The Quarkifier's `test-runtime` step reads the action's TEST model and writes:

- the serialized application model, every artifact at its path below the mounted runfiles: the
  external jars, and the dev modules — the application's and every reloadable workspace
  dependency's class directories, and the workspace artifacts only the tests reach — which are
  read there, not copied: the test JVM never reloads, so it runs from no dev session generation
  and installs no `GenerationSwitch`. The tests' classes are read from the test classes directory;
- the serialized test-mode context (`DevModeLauncher.buildTestModeContext`), with only the
  application module's tests and continuous testing paused;
- `test-mode-runtime.jar`, whose `Class-Path` is the dev jar's system class path
  (`DevModeLauncher.systemClassPath`: the core deployment jars, then the parent-first runtime
  artifacts) followed by `@rules_quarkus//testing:test_mode_runtime`;
- `session-request.properties`, naming the model and the context.

## Invalidation

Bazel owns it. The checkpoint is an action output keyed by its inputs: the suite's test libraries,
the application, the JDK, the JVM flags and the launcher. A change to any of them builds a new
checkpoint, and every test restoring it reruns.
