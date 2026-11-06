# Containerized Quarkus test runtime reuse

The public `quarkus_test` macro packages its declared runtime into an OCI image
and runs the existing retained JUnit/Quarkus session in the guest Docker daemon.
This is enabled for every public `quarkus_test`; consumers do not change their
per-class test targets. Separate-action reuse has been verified for matching
runtime images on hosted BuildBuddy, including matching JVM and application
identities across different invocations. This does not establish reuse across
ERP classes with different runtime images.

## Bazel owns compatibility and test invalidation

`quarkus_test_impl.bzl` still obtains the application graph through the existing
aspects, assembles the explicit TEST model, and chooses the configured Bazel JDK.
It exposes these artifacts and the declared test data using `rules_pkg`'s
`PackageFilesInfo`. `rules_img`'s layer factory, `image_manifest`,
produce the runtime image and its SOCI v2 index. `image_push` publishes that index
to the registry configured by `quarkus.toolchain(test_image_registry = ...,
test_image_repository = ...)` as a prerequisite of the test. No Docker daemon is
required to build or publish the image. Test runfiles contain the publication
receipt and image digests, rather than copies of the image layers.

The manifest's `digest` output is the runtime identity. It includes the JDK,
runtime and deployment classpaths, model, declared data, JVM flags, startup
environment, launcher, and base image. There is no separate runtime identity
action, classpath scan, or worker-input digest calculator.

Test selectors remain outside the image. Generated sidecars have stable paths
inside the image, and OCI layer history omits target labels, so targets differing
only in selection can share its digest. The thin local layer rule delegates
file/directory packaging and metadata generation to the pinned `rules_img` layer factory;
its public `layer_from_tar` rule does not expose the history override.
Targets with genuinely different runtime inputs get different images. The rules
do not combine test libraries or broaden their dependency graphs. Bazel retains
its normal action-level test invalidation and caching.

### Current limitations

Each runtime image currently has one additional gzip layer containing its JDK,
classpaths, application model, test library, and data. The base image is shared,
but a change to any runtime input rebuilds that additional layer. Shared image
layer construction has not yet been implemented.

The launcher names its container by the complete image manifest digest and
replaces an incompatible previous container. Separate per-class test libraries
normally produce different digests, preventing JVM/application reuse between
those classes. The matching-image fixtures below do not cover that ERP case.
Sharing layers alone would not correct this container identity limitation.

The layer factory receives directory artifacts directly, including empty roots
referenced by the application model. An intermediate `pkg_tar` was removed after
the ERP test demonstrated that its tree import omitted empty root directories.

## Test action execution

The existing test launcher first invokes `soci_docker_runtime`. On a cold VM,
this starts the SOCI 0.16.1 snapshotter with the Linux 5.15 ioctl compatibility
patch, an explicitly configured
containerd, and Docker using that containerd with `storage-driver=soci`.
`init-dockerd=false` prevents BuildBuddy from starting its default Docker daemon.
On a retained VM the helper reuses the SOCI-enabled daemon. Configurations and
the snapshotter binary built from checksum-pinned source are declared Bazel
inputs; the daemon's
executable and configurations are installed outside `/workspace` so they do not
prevent workspace unmounting. Existing executor-provided registry credentials
are passed to `docker login`, whose configuration the upstream SOCI keychain
also reads. No registry credentials are embedded in build inputs.
The launcher exports the same `DOCKER_CONFIG` path used by the helper so its own
pulls find those credentials. Containerized tests reserve 20 GB of guest scratch
disk by default for SOCI's span cache and Docker's writable layers; application
execution properties can request more.

The test action probes the container named by the manifest digest using
`docker exec`. A compatible live session is reused. Otherwise the action closes
an incompatible previous session, pulls the immutable registry index with
`docker pull`, and starts
the container. A missing snapshot follows this same cold path. BuildBuddy owns
snapshot selection and preservation; neither Bazel nor BuildBuddy is patched.
SOCI resolves the published index and reads compressed layer ranges on demand.
The Dev Services wrappers use this same daemon and registry-pull path, tagging
the pulled images with their existing Testcontainers/Compose names.

The runtime has host networking and the guest Docker socket for Quarkus Dev
Services. Its JDK and classpath live in Docker's root filesystem. It never binds
the action workspace. This matters because the previous host-JVM implementation
kept files open on `/workspace`; BuildBuddy's recorded VM log showed
`Failed to unmount workspace: device or resource busy`, preventing recycling.
That earlier failure is documented by invocation
`4baba8a7-ca28-46c8-92d6-819302f387e9`, VM log blob
`556f1dd8b1c0a00243845481f41c29ad3824555c76edaf62e1ba8dda948d6908/35813`.

Dev Services that need initialization files must package them in their own
images. A bind path inside the test container is not a path in the Docker
daemon's host filesystem. ERP's SQL initializer now uses the existing
`image_layer`/`image_manifest`/`image_load` pipeline for its SQL script; the
normal Dev Services wrapper supplies its digest-tagged name. Its digest also
keys the configured Compose project, preserving reuse only for matching
initialization inputs. The diagnosed bind failure is recorded in invocation
`3db9d55c-37a3-4a0b-9d07-d3f8628be774`: `sqlcmd` could not open
`/initialize-mssql.sql`, and Docker's mount source was the test image's
`/quarkus/runfiles/_main/web/jvm/devservices/initialize-mssql.sql` path.

`docker exec` starts the existing worker client inside the container. The client
submits selectors and the current action environment to the existing
`GuestTestWorker` socket. `bazel_worker_java` owns request execution and output
capture, while `SessionConsoleCommand` keeps the JUnit session open. The existing
Quarkus session lifecycle extension keeps compatible Quarkus application state
alive between requests. Tests still own clearing their business state; retaining
the runtime does not permit test state to leak.

Each request writes into a container-local request directory. On completion,
`docker cp` retrieves that request's temporary files, undeclared test artifacts,
and JUnit reports. The existing report merger publishes the XML to Bazel and
the launcher preserves the test exit code. The request directory is removed
before the action exits. There is no persistent workspace mount or test-input
copy at launch.

`reuse_runtime = False` still executes in the image, records `reused: false`,
and closes/removes its container after the request.

## Recorded evidence

The historical runtime-reuse results below predate SOCI daemon integration.
The initial SOCI path started Docker/containerd and prepared ECR remote
snapshots on hosted BuildBuddy, but container creation was blocked by the guest's
Linux 5.15 OverlayFS handling of unsupported FUSE `FS_IOC_GETFLAGS` requests.
Invocation `e8d1abe8-cbf1-4748-be25-b8824eced767` records the exact request and
`ENOTTY` response. BuildBuddy's server-side Linux 6.1 guest-kernel option handles
this case; no client execution property exposes that option.

The approved `quarkus/patches/soci_linux_5_15.patch` implements that read-only
query, returning zero inode flags while preserving `ENOTTY` for unsupported
commands. Invocation `f309dcaf-feb2-4c36-b9dd-9c473d2c97ab` passed the ioctl
regression tests and the hosted Ryuk execution test: two remote snapshots and
two absent compressed layer blobs were recorded before Ryuk ran successfully.
This proves lazy image loading and container execution. Quarkus suite and JVM
reuse validation on this SOCI path are separate from that focused check.

Invocation `37e05ffd-cc19-446a-b7d8-d4851c52c4d0` then passed both consumer
Quarkus lifecycle tests through SOCI. The native-launcher test records
`Quarkus runtime reused` and the same JVM PID `396` and start time
`1793954030860` for successive requests. This verifies retained JVM/application
execution with the new image-loading path; it is not a full ERP-suite result.

Every executed test writes a plain-text `runtime-reuse.txt` and a
`TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR/runtime-reuse.part`. Bazel concatenates
the latter into its declared `test.outputs_manifest/ANNOTATIONS` action output:

```text
runtime-reuse.txt
reused: true
result: reused
runtime identity: sha256:...
```

Cold execution records `reused: false` and `result: started`. Disabled reuse
records `reused: false` and `result: reuse-disabled`. Startup failures retain
`reused: false` and `result: startup-failed`. Cached results describe the original
execution; they do not represent a new reuse decision.

The generated-launcher fixture checks retained application identity, independent
reports and output destinations, and the annotations for warm and disabled
requests inside one action. Cross-action verification additionally requires
uncached independent BuildBuddy test actions with matching image digests,
`reused: true` in an uploaded action's ANNOTATIONS, and matching JVM/application
identity. A fixture invoking two launchers inside one action alone is insufficient.

Recorded cross-action evidence:

- Invocation `e7631c3d-625e-4369-a98f-73b847a127c1`, target
  `//tools/quarkus/testing:session_lifecycle_test_native_first`: `reused: false`.
- Invocation `4757e3e0-9c68-469f-b020-f9f1ff044b23`, target
  `//tools/quarkus/testing:session_lifecycle_test_native_second`: `reused: true`.
- Both tests use image
  `sha256:f898f7cd1ac44f275711fb6b14e39c01f351a0dfb2a5ff30c5e2da0993cb0982`.
  Both test logs report JVM PID `370`, JVM start time `1793929035633`, and
  Quarkus application identity `d12fad21-a9cd-47be-bf43-ce1dcdfe832b`.
- `bb download` retrieved both uploaded ANNOTATIONS and logs. The second
  ANNOTATIONS has digest
  `87e0c19db83ccd96e82e3f12d75b04ef00c1c08cc4974514bc44020ff4cc6137/136`.

These results include the empty-directory packaging correction. The same
`4757e3e0-9c68-469f-b020-f9f1ff044b23` invocation also passed ERP's real
`//web/jvm:ApplicationDatabaseTest` after packaging the SQL initializer in its
own image. That invocation was interrupted before the browser test completed;
it is not evidence of a browser pass or a complete repository gate.

Upstream's packaging example is
[examples/oci_images](https://github.com/quarkusio/quarkus-bazel-rules/tree/main/examples/oci_images).
It packages the Fast JAR application with `rules_img`; the test container instead
contains the JUnit runtime so `@QuarkusTest` injection and lifecycle remain intact.
