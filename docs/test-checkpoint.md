# Quarkus test checkpoints

A `quarkus_test` runs its classes in Quarkus test mode (`quarkus:test`), the JVM upstream's
continuous testing runs in. Starting that JVM — the JVM itself, test mode's augmentation and its
warm-up — costs most of a test action's time, and is the same for every test of one suite. A
`quarkus_test_checkpoint` pays it once: a Bazel action starts test mode, lets it go idle and
checkpoints the JVM with the JDK's Warp engine (CRaC, `-XX:CRaCEngine=warp`). Each test that names
the checkpoint takes it as an input, restores the idle JVM and runs its own classes on demand.

## The checkpoint action

`quarkus_test_checkpoint(test = ...)` runs the named `quarkus_test`'s launcher as a build action,
with `QUARKUS_TEST_CHECKPOINT_DIR` naming its output directory. The launcher:

1. prepares the test-mode session (the Quarkifier's `test-runtime` step, below);
2. starts `TestModeRuntimeMain checkpoint` with the runtime's JVM flags and
   `-XX:CRaCEngine=warp -XX:CRaCCheckpointTo=<output>/jvm -XX:CPUFeatures=generic`;
3. the JVM starts test mode with a first run that selects no test class, pauses continuous testing
   (`TestSupport.stop`) and calls `org.crac.Core.checkpointRestore()`, so the image holds test mode
   started and idle;
4. archives the runtime directory, which holds the session the JVM reads, as `runtime.tar` beside
   the image.

Generic CPU features let a test action on another executor's CPU restore the image. The JDK's
resource policies (`test_runtime_resource_policies.yaml`) leave the files below
`/tmp/rules-quarkus` open across the checkpoint and close sockets.

`tools/quarkus/defs.bzl`'s `quarkus_test_classes` declares one checkpoint per suite, over a
`quarkus_test` holding every class of the suite, and gives every class's test that checkpoint.

## The restoring test

A `quarkus_test` with `checkpoint` set extracts `runtime.tar`, exports the action's class selection
(`QUARKUS_TEST_SELECTION`) and reports directory (`QUARKUS_TEST_REPORTS_DIR`), and starts the JDK
with `-XX:CRaCRestoreFrom=<checkpoint>/jvm`. The JDK updates `System.getenv()` on restore, so the
restored JVM reads the action's environment; it runs the selected classes with
`runSpecificTestSynchronously`, writes their JUnit XML and exits with their result.

A `quarkus_test` without a checkpoint starts the same JVM directly (`TestModeRuntimeMain run`), with
its classes as test mode's first run.

## Fixed paths

The engine reopens the files the JVM held at the paths it opened them by, so the test JVM reads
everything at the same paths in the checkpoint action and in every restoring action:

| Path | Holds |
| --- | --- |
| `/tmp/rules-quarkus` | a ramfs holding everything below |
| `/tmp/rules-quarkus/runfiles` | the action's runfiles, bind-mounted |
| `/tmp/rules-quarkus/runtime` | the session and the jar the JVM starts from |
| `/tmp/rules-quarkus/test-jvm.log` | the JVM's output, printed into the test log |

The JVM's working directory, `TEST_TMPDIR` and `TEST_UNDECLARED_OUTPUTS_DIR` are below the runtime
directory too.

## The session

The Quarkifier's `test-runtime` step reads the action's TEST model and writes:

- the session's dev modules — the application's and every reloadable workspace dependency's class
  directories, and the test classes of the test targets holding the selected classes
  (`DevSession.selectTestClassOutputs`) — copied into the session's first generation;
- the serialized application model, every other artifact at its path below the mounted runfiles;
- the serialized test-mode context (`DevModeLauncher.buildTestModeContext`), with only the
  application module's tests and continuous testing paused;
- `test-mode-runtime.jar`, whose `Class-Path` is the dev jar's system class path
  (`DevModeLauncher.systemClassPath`: the core deployment jars, then the parent-first runtime
  artifacts) followed by `@rules_quarkus//testing:test_mode_runtime`;
- `session-request.properties`, naming the session, the model and the context.

## Invalidation

Bazel owns it. The checkpoint is an action output keyed by its inputs: the suite's test libraries,
the application, the JDK, the JVM flags and the launcher. A change to any of them builds a new
checkpoint, and every test restoring it reruns.
