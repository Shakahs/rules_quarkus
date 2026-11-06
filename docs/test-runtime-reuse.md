# Opportunistic test runtime reuse

Status: `quarkus_test` enables the retained worker by default. A focused
BuildBuddy run passed the ERP `ApplicationDatabaseTest`, request environment
isolation, retained CDI identity and orderly shutdown checks. Full-suite reuse
verification is pending; these focused results do not establish that outcome.

The full repeated run (`--runs_per_test=2`), BuildBuddy invocation
`90a6425a-2dd2-4c07-8bea-2e3c7e2743d3`, has captured the native-launcher
fixture starting and reusing runtime `fc7dbb05834e8324c60341c78cfd9eeaefdc7ac25b261349079c4e74cc54bc1c`.
Its `run_2_of_2/test.log` records JVM PID `620` and start time
`1793922135352` for both requests, one application startup, and both requests
passing. This proves logging and reuse within that fixture's action; it does
not yet establish reuse between separate ERP test actions or a passing full gate.

The requested execution model preserves each Bazel test action and its declared
inputs. A short-lived action client submits its test to a JVM inside the
BuildBuddy Firecracker guest. Snapshot restoration is optional: a cold guest must
start the runtime normally. Bazel and BuildBuddy remain unmodified.

The existing model-assembly action combines Bazel worker-protocol input digests
for the selected model artifacts, classpath, JDK, data and launch configuration.
It emits the runtime key alongside the model, without reading runtime files
to hash their contents or registering a separate identity action. The launcher
reads that identity and connects to its endpoint. A different identity closes
the previous worker before starting the replacement. Different test classpaths
therefore restart; this implementation does not merge test dependencies or
decide which tests Bazel should rerun. Inputs are used from the Bazel workspace,
without copying a private runtime tree.

Each executed test writes plain text `runtime-reuse.txt` into Bazel's
`TEST_UNDECLARED_OUTPUTS_DIR`. The artifact records the runtime identity and a
result of `started` or `reused`, and is retained with the test outputs even
when console output is hidden. `reused` means the launcher connected to the
existing worker; application lifecycle assertions separately verify that
Quarkus stayed running. Cached test results contain evidence from the original
execution, not a new reuse decision.

The consuming workspace sets `--nozip_undeclared_test_outputs` to retain
individual text files. The launcher fixture contains `first/runtime-reuse.txt`
and `second/runtime-reuse.txt` for its two internal requests; an ordinary
Quarkus test execution produces one `runtime-reuse.txt`.

The launcher also writes the record as a documented Bazel test annotation
(`TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR/runtime-reuse.part`). Bazel's test
setup concatenates it into `test.outputs_manifest/ANNOTATIONS`, a plain-text
file explicitly declared by the test execution action. This makes the record
an action output without ZIP packaging. The native-launcher fixture isolates
its internal requests' annotations; verify action output publication using
the directly executed native test target.

Verified in invocation `077b5f99-6d8c-460e-a90d-f8fa50bd1f93`: both the
direct native test and launcher reuse test passed. The direct test's execution
log records `test.outputs_manifest/ANNOTATIONS` under `actualOutputs`, with
digest `2c39a5e22aa098e2ebb686675b11e938fb6c960bbb78b89ddeff146d17ba9c95/117`.
Downloading that digest with `bb download` returned the plain-text `started`
record and runtime identity. The launcher test verifies the `reused` annotation
matches its second request's runtime record.

Each request carries its action environment using Java Properties inside the
standard WorkRequest arguments. System Lambda applies and restores that
environment. JUnit selectors and report directories belong to the request.
`--shutdown-worker` is a rules_quarkus command, not a standard Bazel command;
its response is sent after the JUnit session and Quarkus application close.

## BuildBuddy Firecracker execution trace

Inspected through dependency MCP on 2026-11-05, using BuildBuddy
`refs/heads/master` and Bazel `refs/tags/9.3.2rc3`. These are source findings;
the hosted BuildBuddy deployment's exact revision was not established.

The consumer already requests Firecracker, Docker in the guest, runner recycling,
and remote snapshots in `web/jvm/BUILD.bazel`'s
`APP_TEST_REMOTE_EXEC_PROPERTIES`, with recycling key `erp-devservices@10`.
The missing integration is the Quarkus test process lifecycle.

1. **Select a VM snapshot or boot a guest.**
   [`pool.Get`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/remote_execution/runner/runner.go#L1245-L1280)
   creates a fresh host-side task runner when Firecracker chunked snapshot sharing
   is enabled. It explicitly bypasses the ordinary host runner pool.
   [`NewContainer`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/remote_execution/containers/firecracker/firecracker.go#L875-L901)
   looks for an eligible snapshot when recycling is enabled.
   [`Create`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/remote_execution/containers/firecracker/firecracker.go#L2275)
   chooses restore or cold creation;
   [`LoadSnapshot`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/remote_execution/containers/firecracker/firecracker.go#L1307)
   restores the disks and memory and resumes the VM. Guest process state can
   therefore be retained even though the host task runner is new.
2. **Supply this action's inputs.**
   [`createAndAttachWorkspace`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/remote_execution/containers/firecracker/firecracker.go#L1658-L1703)
   creates and attaches a new workspace disk and mounts it at `/workspace`.
   Guest initialization describes the persistent writable root/scratch storage
   and the replaceable workspace disk explicitly in
   [`goinit`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/cmd/goinit/main.go#L234-L273).
3. **Start the action command.**
   [`runner.Run`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/remote_execution/runner/runner.go#L529-L533)
   calls `Container.Exec` for an ordinary action.
   [`vmexec_client.Execute`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/remote_execution/vmexec_client/vmexec_client.go#L61-L80)
   sends arguments, environment, working directory, and user over `ExecStreamed`.
   Guest [`newCommand`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/vmexec/vmexec.go#L506-L517)
   calls `exec.Command` to start a new process. It does not attach an action to
   an existing JVM. The
   [`vmexec` service](https://github.com/buildbuddy-io/buildbuddy/blob/master/proto/vmexec.proto#L10-L35)
   has command execution and VM preparation operations, not a resident-JVM
   request operation.
4. **Wait for command completion and collect outputs.**
   Guest [`command.Run`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/vmexec/vmexec.go#L687-L711)
   waits for the command and returns its exit status and output.
   [`FirecrackerContainer.Exec`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/remote_execution/containers/firecracker/firecracker.go#L2832-L2889)
   then unmounts the workspace, pauses the VM, copies output files to the host,
   and resumes it. Failed unmount or a busy workspace prevents recycling.
   The executor then
   [uploads the action results](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/remote_execution/executor/executor.go#L519-L535).
5. **Save reusable guest state.**
   [`TryRecycle`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/remote_execution/runner/runner.go#L1617-L1675)
   calls `Container.Pause` after eligible actions.
   [`pause`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/remote_execution/containers/firecracker/firecracker.go#L3237-L3315)
   replaces the workspace drive with an empty file, pauses the VM, creates a
   snapshot when policy permits, stops the host VM resources, and saves the
   snapshot. Snapshot selection and process preservation remain BuildBuddy's
   responsibility. No test requires a snapshot hit for correctness.

### Consequences for the test launcher

- **A local handoff is necessary.** A fresh native test action must tell the
  retained JVM which test to run and receive that test's result. Snapshotting
  preserves the JVM but does not perform that handoff. This is communication
  between two processes inside one guest, not another remote execution service.
  BuildBuddy's existing guest RPC does not supply the missing operation.
- **Do not use the host worker adapter as snapshot reconnection.**
  [`sendPersistentWorkRequest`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/remote_execution/runner/runner.go#L571-L582)
  sees a nil worker in the fresh host task runner and calls
  [`persistentworker.Start`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/remote_execution/persistentworker/persistentworker.go#L77-L150),
  which creates new pipes and starts a new `Container.Exec`. It does not find the
  JVM in restored memory. This is a reconnection gap, not a claim that native
  test actions are categorically excluded by `persistentworker.Key`.
- **Detach the retained JVM from test cleanup.** Bazel's
  [`test-setup.sh`](https://github.com/bazelbuild/bazel/blob/9.3.2rc3/tools/test/test-setup.sh#L299-L312)
  kills the test child's process group after it finishes. Simply backgrounding
  Java in that group is insufficient. The retained process needs its own process
  group and independent standard streams. BuildBuddy's
  [`commandutil`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/remote_execution/commandutil/commandutil.go#L225-L250)
  additionally kills the command's process tree on cancellation; successful
  normal completion itself does not trigger that tree cleanup.
- **Use BuildBuddy's workspace inputs.** BuildBuddy supports
  `preserve-workspace=true` and `clean-workspace-inputs` patterns. With preservation,
  [`workspacePathsToExtract`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/remote_execution/containers/firecracker/firecracker.go#L4042-L4051)
  copies the whole guest workspace back, and
  [`Workspace.Clean`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/remote_execution/workspace/workspace.go#L698-L744)
  removes declared outputs while retaining other contents. Selective input
  cleanup protects the current action's inputs. The launcher uses the JDK and
  artifacts supplied by Bazel in that workspace. It does not copy a private
  runtime tree or replace BuildBuddy's input materialization and preservation.
  The socket, logs and generated Quarkus temporary files live in guest scratch
  storage. Each request must finish its outputs before its launcher exits.
- **Let the Bazel DAG define runtime identity.**
  [`SnapshotKeySet`](https://github.com/buildbuddy-io/buildbuddy/blob/master/enterprise/server/remote_execution/snaploader/snaploader.go#L69-L97)
  uses platform, VM configuration, instance, branch, runner, and snapshot-version
  identity. It does not use the action's input-root digest to invalidate a
  retained Java application. Model assembly combines Bazel's content digests
  for declared application artifacts, resources, runtime/deployment dependencies,
  selected JDK, and launch configuration. Bazel owns rebuilding and caching
  its outputs. Tests retain their own selectors, reports, and test-only inputs.
  The resident runtime compares the
  identity supplied by the current action with its loaded identity; it does not
  rediscover dependencies or scan the project for changes. An identity change
  causes a full restart. A missing resident runtime starts normally, even if
  Bazel obtained the runtime artifacts from cache. Starting a live process is
  therefore still performed at test execution, not treated as a cached build
  output. The Quarkus augmentation boundary below must be resolved before
  claiming that arbitrary test-class changes leave this shared identity intact.

The implementation shape follows directly: normal Bazel test action → existing
rules launcher → guest-local retained JVM → existing JUnit/Quarkus execution →
current action's results → launcher exit → BuildBuddy output collection and
optional snapshot. A cold guest starts that JVM; a compatible warm guest uses
it. This trace establishes the execution route, not yet the separate Quarkus
augmentation compatibility issue below.

### Validation completed so far

`./test.sh -- @com_clementguillot_rules_quarkus//quarkus/testing/runtime:session_console_test`
passed in BuildBuddy invocation
[`9363aca2-c36f-4b26-b8be-747284c07eaa`](https://app.buildbuddy.io/invocation/9363aca2-c36f-4b26-b8be-747284c07eaa).
It verifies a retained JUnit launcher session across separate class selections,
separate XML reports, and a successful request following a failed request.
That focused test does not validate Quarkus application reuse or guest-local dispatch.

The consumer fixture `//tools/quarkus/testing:session_lifecycle_test` subsequently
passed in invocation
[`8cad0ce8-34d3-4fa3-a344-0edd97e69e42`](https://app.buildbuddy.io/invocation/8cad0ce8-34d3-4fa3-a344-0edd97e69e42).
Two separate JUnit requests injected the same application-scoped bean identity,
with one Quarkus startup and no shutdown between requests. Closing the retained
JUnit launcher session at the end caused one shutdown. The test also verified
independent XML reports. Both classes were available to that fixture initially;
this is not evidence of loading a later action's independently compiled classes.

`GuestTestWorker` uses the existing `bazel_worker_java` request handler and
protobuf messages over a guest-local Unix-domain socket. Each action connection
submits one singleplex request; the handler retains one `SessionConsoleCommand`
across connections and owns output capture and request execution. The socket
adapter exists because BuildBuddy starts a fresh action command and does not
reattach it to the process restored in the guest snapshot. It does not replace
BuildBuddy scheduling or snapshot management.

The socket fixture passed in Firecracker invocation
[`071be3b3-82da-4324-8985-92150e7c35d0`](https://app.buildbuddy.io/invocation/071be3b3-82da-4324-8985-92150e7c35d0),
using `./test.sh --experimental_remote_downloader= -- //tools/quarkus/testing:session_lifecycle_test`.
Three separate client JVMs sent a successful request, an intentionally failing
request, and another successful request. All three reached the same injected
application instance; Quarkus started once and shut down only after the endpoint
was explicitly closed at the end of the fixture. The failure returned exit code
1 to its client without leaking into the next client's output or earlier XML.
The clients and worker still belong to one enclosing Bazel test action. This
does not validate detached startup, snapshot reuse, request environment refresh,
or independently changing test classpaths.

The fixture then moved the worker into its own JVM and passed in invocation
[`5f5e3631-2929-4773-872e-c0cddc372692`](https://app.buildbuddy.io/invocation/5f5e3631-2929-4773-872e-c0cddc372692).
It verifies that Quarkus startup logs return to the first client, that those logs
and the failed request's output do not leak into the final client response, and
that SIGTERM closes the JUnit session and emits exactly one application shutdown
event. JUnit session creation is lazy so Quarkus logging initializes after the
existing worker handler installs its process-wide output capture. This remains
one enclosing Bazel action, without detached native-launcher integration.

### Existing daemon libraries considered

Nailgun already implements command delivery, client I/O, environment metadata,
and disconnect notifications. Its original
[`NGServer`](https://github.com/facebook/nailgun/blob/main/nailgun-server/src/main/java/com/facebook/nailgun/NGServer.java)
unconditionally installs a SecurityManager, which is unavailable on the selected
JDK. The repository also declares itself unmaintained in its README.

The Bleep fork's
[`NGServer`](https://github.com/alexarchambault/nailgun/blob/main/nailgun-server/src/main/java/com/martiansoftware/nailgun/NGServer.java)
does not install that SecurityManager. Its optional stream redirection is
thread-local, and `NGSession` initializes it for each request thread. That does
not by itself redirect retained Quarkus application threads to the current
action. With redirection disabled, callers must supply their own output capture.
These sources were inspected through dependency MCP; the fork was not executed
or rejected as categorically unusable.

The implementation continues to use `bazel_worker_java` for request execution,
response encoding, and process-wide output capture. Custom transport code is
limited to adapting separate guest-local socket connections to its existing
`WorkerMessageProcessor` interface. No scheduler or test-selection engine is
implemented by the adapter. The protobuf format is an implementation choice
for this library reuse, not a Firecracker or JVM-persistence requirement.

`QuarkusModelAssembly` accepts the standard Bazel worker protocol using
`bazel_worker_java`. BuildBuddy populates `WorkRequest.inputs` from its workspace
input map, using the digests supplied by Bazel. The assembler selects the runtime
closure from that metadata, combines the digests and the newly assembled model,
and writes `<target>.runtime-key`. No runtime artifact bytes are rehashed.
BuildBuddy supplies serialized REAPI `FileNode` metadata. The assembler decodes
it with upstream generated protobuf classes and removes the incidental basename;
content digests and executable metadata remain part of the key. This reuse-key
path requires BuildBuddy's metadata encoding. The model assembly execution group
enables workspace preservation so BuildBuddy supplies its input map, with stale
workspace inputs cleaned before each action.
The workspace already enables `--experimental_remote_mark_tool_inputs`, which
lets BuildBuddy route this worker-capable action to its persistent-worker adapter.
If worker digests are absent, generation of a reuse key fails rather than
silently falling back to file hashing. The old standalone identity rule, tool,
and content-hashing tests have been removed.

Every test launcher writes a `runtime-reuse.part` annotation, which Bazel collects
in the plain-text `test.outputs_manifest/ANNOTATIONS` action output. Its
`reused: true` or `reused: false` field describes that test execution. Tests with
runtime reuse disabled explicitly record `reused: false`.

Verification on 2026-11-05:

- Invocation `a708891e-a99d-4dde-8ac3-25ce80eb43d5`: digest unit tests,
  generated-launcher integration tests, and `ApplicationDatabaseTest` all passed.
  The launcher integration verified identical JVM PID/start time and application
  identity across requests, `reused: true` on the second request, and
  `reused: false` when reuse is disabled.
- Invocation `830f5b75-c900-41ee-a158-41ddbc21d7f8`: four uncached test targets
  passed. The execution log lists `test.outputs_manifest/ANNOTATIONS` in each
  test action's actual outputs. `bb download` verified the cold-start, disabled,
  and ERP annotation blobs. The ERP blob is
  `01bfe16b9e04e14287b327b43f60f4dd940535cbaf03707233c7518b0f39197a/131`
  and contains `reused: false` and `result: started`.
- An action query over `ApplicationDatabaseTest`'s dependency graph returned no
  `QuarkusTestRuntimeIdentity` actions; source searches found no remaining old
  identity action, tool, or rule references.

### Separate BuildBuddy action verification remains incomplete

The generated-launcher test above exercises two requests inside one action. It
does not prove that BuildBuddy saves and restores the resident JVM between
separate actions.

Sequential uncached actions in invocations
`7812f37f-6d34-4360-8d86-f24438d29141` and
`71e4aea6-3f3f-4c92-a353-4cc4ad9ff0ba` both recorded `reused: false`.
BuildBuddy's GetExecution metadata showed that each restored an older snapshot.
The first action's reported new snapshot ID,
`a79ac2ad-1169-4b3f-9f04-b1ae5ae270a2`, returned `SNAPSHOT_NOT_FOUND` when
explicitly requested in invocation `3d548d39-2dca-46f7-9421-6581544e6797`.
The metadata's `savedRemoteSnapshot` flag describes the intended save policy,
not successful finalization.

Invocation `4baba8a7-ca28-46c8-92d6-819302f387e9` enabled BuildBuddy's supported
`debug-enable-vm-logs` property. Its recorded `vm_log_tail.txt` blob,
`556f1dd8b1c0a00243845481f41c29ad3824555c76edaf62e1ba8dda948d6908/35813`,
contains `Failed to unmount workspace: device or resource busy` at line 374.
Upstream `FirecrackerContainer.Exec` sets `DoNotRecycle` on workspace unmount
failure, and the executor respects that flag. The current retained JVM executes
the Bazel-provided JDK and classpath from that mount. Cross-action runtime reuse
is therefore not verified or complete with this implementation.

The workspace configuration also used the unsupported read property
`remote-snapshot-read-policy`. It has been corrected to `snapshot-read-policy`.
`remote-snapshot-save-policy` was already correct. Correcting the read property
alone did not resolve the unmount failure.

## Required dependency boundaries

Each test retains its own compiled test library and fixtures. A shared target
containing every test library would broaden action invalidation and is not an
acceptable implementation. Retained classes from an earlier action cannot become
undeclared inputs to the current action.

The existing compiled application and dependency artifacts are already shared.
`quarkus_test_impl.bzl` assembles a target-specific explicit model; the test
launcher serializes it against that action's actual runfiles paths. This TEST
serialization does not itself augment the application: Quarkus's JUnit discovery
subsequently performs augmentation.

## Verified Quarkus classloading boundary

Source inspected through dependency MCP at Quarkus tag `3.40.1.1`:

1. [`AppMakerHelper.prepare`](https://github.com/quarkusio/quarkus/blob/3.40.1.1/test-framework/junit/src/main/java/io/quarkus/test/junit/AppMakerHelper.java#L52)
   indexes the test classes and supplies that index to `TestBuildChainFunction`.
   `getStartupAction` calls `createInitialRuntimeApplication` on the resulting
   augmentor.
2. [`TestBuildChainFunction`](https://github.com/quarkusio/quarkus/blob/3.40.1.1/test-framework/junit/src/main/java/io/quarkus/test/junit/TestBuildChainFunction.java)
   produces test annotation and test-class bean build items, and passes the test
   index to extension-provided build-chain customizers.
3. [`TestsAsBeansProcessor`](https://github.com/quarkusio/quarkus/blob/3.40.1.1/extensions/arc/deployment/src/main/java/io/quarkus/arc/deployment/TestsAsBeansProcessor.java)
   makes test annotations bean-defining and registers explicit test-class beans
   during the build.
4. [`QuarkusTestExtension.createActualTestInstance`](https://github.com/quarkusio/quarkus/blob/3.40.1.1/test-framework/junit/src/main/java/io/quarkus/test/junit/QuarkusTestExtension.java)
   calls `runningQuarkusApplication.instance(testClass)`.
5. [`RunningQuarkusApplicationImpl.instance`](https://github.com/quarkusio/quarkus/blob/3.40.1.1/core/deployment/src/main/java/io/quarkus/runner/bootstrap/RunningQuarkusApplicationImpl.java)
   loads the class through the application's classloader, then obtains it using
   `CDI.current().select(actualClass, qualifiers).get()`.

Consequently, keeping the JUnit session, application state, and facade
classloader open does not allow an independently compiled, previously absent
test class to run against the existing application. Adding its class bytes alone
does not add its CDI bean or apply its build-chain contributions.

This is a source-established limitation of the proposed lifecycle-only change,
not a failure of Firecracker process persistence. It has not been reproduced in a
new executable test, and does not prove that a broader Quarkus redesign is
impossible.

### Runtime injection APIs checked

The follow-up inspection of the same Quarkus version found:

- [`BeanManagerImpl`](https://github.com/quarkusio/quarkus/blob/3.40.1.1/independent-projects/arc/runtime/src/main/java/io/quarkus/arc/impl/BeanManagerImpl.java)
  implements `createAnnotatedType`, `getInjectionTargetFactory`, both
  `createBean` overloads, and `createInterceptionFactory` by throwing
  `UnsupportedOperationException`. Standard CDI unmanaged-instance injection
  therefore does not supply the missing extension point.
- [`ArcContainerImpl`](https://github.com/quarkusio/quarkus/blob/3.40.1.1/independent-projects/arc/runtime/src/main/java/io/quarkus/arc/impl/ArcContainerImpl.java)
  loads `ComponentsProvider` instances at construction and stores immutable bean
  collections. Its public `instance(InjectableBean)` overload can instantiate an
  already supplied bean definition; it does not discover, augment, or register
  a newly loaded test class. Using it would require providing the bean definition
  and preserving its injection/interception and build-chain semantics.
- [`QuarkusComponentTestExtension`](https://github.com/quarkusio/quarkus/blob/3.40.1.1/test-framework/junit-component/src/main/java/io/quarkus/test/component/QuarkusComponentTestExtension.java)
  has its own private field-injection helpers and initializes a component-test
  ArC container. It is not an API for attaching `@QuarkusTest` classes to an
  existing full application and cannot be substituted without changing test
  semantics.

No supported late test-class attachment API was found in these paths. Supporting
it would require a broader Quarkus test-instance/augmentation design than the
previously proposed state-ownership and classloader-cleanup patch. Merely
retaining the process is not that design.

## Current verification scope

The current objective is reuse when action inputs are unchanged. Differing
compiled test classpaths change the runtime identity and require replacement;
late attachment of new test beans is not required for this objective. The
classloading investigation above is historical context, not a reason to block
unchanged-input reuse.

Every caller of the generated `quarkus_test` macro enables reuse by default.
The full gate with `--runs_per_test=2` checks repeated action executions;
snapshot reuse remains opportunistic. Verify actual warm executions using the
runtime identity, JVM PID/start time, and absence of a second application startup.
Do not count a cached test result as an execution or a fixture-only result as
proof of full-suite success.

Each action retains its declared dependencies. BuildBuddy supplies workspace
inputs; the launcher does not copy them. Results and test cleanup remain
request-specific. Dev Services reuse remains owned by Quarkus configuration.
