# The container services of a Quarkus application's tests and dev mode (quarkus_dev_services.bzl),
# sourced by the test launchers and the dev launcher, whose RUNFILES_DIR names their runfiles tree.

# Each image the services start, by the variable naming it to the Compose file and the
# application's configuration, and the file holding its digest.
DEV_SERVICE_IMAGE_VARIABLES=(%{image_variables})
DEV_SERVICE_IMAGE_DIGESTS=(%{image_digests})
DEV_SERVICE_IMAGE_REPOSITORY=%{image_repository}
# The Compose project the tests start: its file, profiles, the prefix of its name and the images
# whose digests complete it.
DEV_SERVICES_COMPOSE_FILE=%{compose_file}
DEV_SERVICES_COMPOSE_PROFILES=(%{compose_profiles})
DEV_SERVICES_COMPOSE_PROJECT=%{compose_project}
DEV_SERVICES_COMPOSE_PROJECT_IMAGES=(%{compose_project_images})
DEV_SERVICES_DOCKER_RUNTIME=%{docker_runtime}
DEV_SERVICES_CONTAINER_STORE=%{container_store}
DEV_SERVICES_CONTAINER_STORE_METADATA=%{container_store_metadata}
# The services whose data a test checkpoint writes into its output and a test restoring it starts
# from, and the Compose files mounting declared prebaked inputs or checkpoint inputs directly.
CHECKPOINTED_SERVICES=(%{checkpointed_services})
CHECKPOINTED_SERVICE_DATA_COMPOSE_FILE=%{checkpointed_service_data_compose_file}
PREBAKED_SERVICES=(%{prebaked_services})
PREBAKED_SERVICE_DIRECTORIES=(%{prebaked_service_directories})
PREBAKED_SERVICE_DATA_COMPOSE_FILE=%{prebaked_service_data_compose_file}

# UTC with milliseconds, as the Quarkus log and the snapshotter's log time their own lines.
log_dev_services_phase() {
  echo "$(date -u +%Y-%m-%dT%H:%M:%S.%3NZ) $*"
}

# Exports each image's immutable name in the containerd store.
export_dev_service_images() {
  local index digest
  for index in "${!DEV_SERVICE_IMAGE_VARIABLES[@]}"; do
    digest=$(<"$RUNFILES_DIR/${DEV_SERVICE_IMAGE_DIGESTS[$index]}")
    export "${DEV_SERVICE_IMAGE_VARIABLES[$index]}=$DEV_SERVICE_IMAGE_REPOSITORY@$digest"
  done
}

# Exports the image variables and, with a Compose file, the Compose project's name in
# RULES_QUARKUS_COMPOSE_PROJECT, by which the application's test profile finds the project: its
# prefix, then 16 hex digits of each of its images' digests, so a project of other images is
# another project. Dev mode's continuous tests run under the test profile too.
export_dev_service_variables() {
  export_dev_service_images
  if [ -z "$DEV_SERVICES_COMPOSE_FILE" ]; then
    return 0
  fi
  local name="$DEV_SERVICES_COMPOSE_PROJECT" variable reference digest
  for variable in "${DEV_SERVICES_COMPOSE_PROJECT_IMAGES[@]}"; do
    reference="${!variable}"
    digest="${reference##*@}"
    name+="${digest:7:16}"
  done
  export RULES_QUARKUS_COMPOSE_PROJECT="$name"
}

# The Docker daemon the services run on. A machine already running one with a snapshotter of its
# own, a developer's, runs them there. A configured container store is mounted directly from
# the action inputs and opened by containerd's standard overlayfs snapshotter.
start_dev_services_container_runtime() {
  if [ -n "$DEV_SERVICES_CONTAINER_STORE" ]; then
    if [ -n "${RETAINED_DEV_SERVICES_DIR:-}" ]; then
      local store="$RETAINED_DEV_SERVICES_DIR/images.squashfs"
      local metadata="$RETAINED_DEV_SERVICES_DIR/metadata.ext4"
      if [ ! -f "$store" ]; then
        cp --reflink=auto --sparse=always "$RUNFILES_DIR/$DEV_SERVICES_CONTAINER_STORE" "$store"
        cp --reflink=auto --sparse=always "$RUNFILES_DIR/$DEV_SERVICES_CONTAINER_STORE_METADATA" "$metadata"
        log_dev_services_phase "compressed container store retained outside the action workspace"
      fi
      "$RUNFILES_DIR/$DEV_SERVICES_DOCKER_RUNTIME" start "$store" "$metadata"
      return
    fi
    "$RUNFILES_DIR/$DEV_SERVICES_DOCKER_RUNTIME" start \
      "$RUNFILES_DIR/$DEV_SERVICES_CONTAINER_STORE" "$RUNFILES_DIR/$DEV_SERVICES_CONTAINER_STORE_METADATA"
    return
  fi
  local driver
  driver=$(docker info --format '{{.Driver}}' 2>/dev/null || true)
  if [ -n "$driver" ] && [ "$driver" != overlayfs ]; then
    log_dev_services_phase "Docker runtime: this machine's, storage-driver=$driver"
    return 0
  fi
  RUNFILES_DIR="$RUNFILES_DIR" TEST_TMPDIR="${TEST_TMPDIR:-}" "$RUNFILES_DIR/$DEV_SERVICES_DOCKER_RUNTIME"
  export DOCKER_CONFIG=/root/.docker
}

# The store is an action input: stop its daemons and unmount its filesystem before VM recycling.
release_dev_services_container_runtime() {
  if [ -n "$DEV_SERVICES_CONTAINER_STORE" ]; then
    if [ -n "${RULES_QUARKUS_COMPOSE_PROJECT:-}" ]; then
      docker compose --project-name "$RULES_QUARKUS_COMPOSE_PROJECT" \
        --file "$RUNFILES_DIR/$DEV_SERVICES_COMPOSE_FILE" --profile '*' \
        down --volumes --timeout 120 </dev/null
    fi
    "$RUNFILES_DIR/$DEV_SERVICES_DOCKER_RUNTIME" stop
  fi
}

# Starts the Docker runtime, exports the image variables and starts the Compose project, returning
# once every service is running (`up --wait`). Standalone launchers stop the project's containers
# after the test JVM exits. Resident launchers retain the services outside the action workspace.
#
# Arguments, for the test checkpoint action and a test restoring its checkpoint: `checkpoint` and
# the checkpoint's directory of service data in the action's output, which receives the data
# after the checkpointed services stop, or `restore` and that directory in the action's inputs.
# `retained` stages the prebaked inputs once outside the workspace and reuses running services.
# Other starts bind-mount the prebaked inputs. A restoring test also waits for readiness.
start_dev_services() {
  local checkpoint_mode="${1:-}" checkpointed_service_data="${2:-}"
  if [ "$checkpoint_mode" = retained ]; then
    export_dev_service_variables
    RETAINED_DEV_SERVICES_DIR="/var/lib/quarkus-retained-services/$RULES_QUARKUS_COMPOSE_PROJECT"
    mkdir -p "$RETAINED_DEV_SERVICES_DIR"
  fi
  start_dev_services_container_runtime
  export_dev_service_variables
  if [ -z "$DEV_SERVICES_COMPOSE_FILE" ]; then
    return 0
  fi
  local profile
  local pull_arguments=()
  if [ -n "$DEV_SERVICES_CONTAINER_STORE" ]; then
    pull_arguments=(--pull never)
  fi
  DEV_SERVICES_COMPOSE_ARGUMENTS=(--project-name "$RULES_QUARKUS_COMPOSE_PROJECT" --file "$RUNFILES_DIR/$DEV_SERVICES_COMPOSE_FILE")
  for profile in "${DEV_SERVICES_COMPOSE_PROFILES[@]}"; do
    DEV_SERVICES_COMPOSE_ARGUMENTS+=(--profile "$profile")
  done
  if [ "${#CHECKPOINTED_SERVICES[@]}" -gt 0 ]; then
    if [ "$checkpoint_mode" = retained ]; then
      local index service directory
      for index in "${!PREBAKED_SERVICES[@]}"; do
        service="${PREBAKED_SERVICES[$index]}"
        directory="$RETAINED_DEV_SERVICES_DIR/$service"
        if [ ! -d "$directory" ]; then
          mkdir -p "$directory"
          cp -a "$RUNFILES_DIR/${PREBAKED_SERVICE_DIRECTORIES[$index]}/." "$directory/"
        fi
        export "RULES_QUARKUS_PREBAKED_SERVICE_DATA_$index=$directory"
      done
      DEV_SERVICES_COMPOSE_ARGUMENTS+=(--file "$RUNFILES_DIR/$PREBAKED_SERVICE_DATA_COMPOSE_FILE")
    else
      mount_checkpointed_service_data "$checkpoint_mode" "$checkpointed_service_data"
    fi
  fi
  log_dev_services_phase "Compose project starting: $RULES_QUARKUS_COMPOSE_PROJECT"
  docker compose "${DEV_SERVICES_COMPOSE_ARGUMENTS[@]}" up --detach --wait "${pull_arguments[@]}" </dev/null
  log_dev_services_phase "Compose project running: $RULES_QUARKUS_COMPOSE_PROJECT"
  if [ "$checkpoint_mode" = retained ]; then
    local container
    for container in $(docker compose "${DEV_SERVICES_COMPOSE_ARGUMENTS[@]}" ps --quiet </dev/null); do
      docker inspect --format 'retained service: {{index .Config.Labels "com.docker.compose.service"}} container={{.Id}} started_at={{.State.StartedAt}}' "$container"
    done
  fi
  if [ "$checkpoint_mode" = restore ]; then
    await_dev_service_readiness_logs
  fi
}

# Waits for each running service's readiness line: the regular expression its
# io.quarkus.devservices.compose.wait_for.logs label names, which a whole line of its log matches,
# as Quarkus waits for it before an application starts. A restored JVM's application is already
# started and connects at once, and `up --wait` returns as soon as a service without a healthcheck
# is running. A service whose log ends without the line fails the test.
await_dev_service_readiness_logs() {
  local container pattern service log_stream log_stream_pid
  for container in $(docker compose "${DEV_SERVICES_COMPOSE_ARGUMENTS[@]}" ps --quiet </dev/null); do
    pattern=$(docker inspect --format '{{index .Config.Labels "io.quarkus.devservices.compose.wait_for.logs"}}' "$container")
    if [ -z "$pattern" ]; then
      continue
    fi
    service=$(docker inspect --format '{{index .Config.Labels "com.docker.compose.service"}}' "$container")
    log_dev_services_phase "waiting for $service to log a line matching $pattern"
    # The follower is the process substitution's own process, so the wait can stop it.
    exec {log_stream}< <(exec docker logs --follow "$container" 2>&1 </dev/null)
    log_stream_pid=$!
    # Retain the matching line, including the database's own timestamp, so startup time can be
    # distinguished from delivery of the readiness signal without delaying the wait.
    grep --max-count=1 --extended-regexp --line-regexp "$pattern" <&"$log_stream"
    kill "$log_stream_pid" 2>/dev/null || true
    exec {log_stream}<&-
    log_dev_services_phase "$service ready"
  done
}

# Mounts each service's declared prebaked directory, or a restoring test's checkpoint directory,
# directly from Bazel inputs. A Firecracker action's inputs are its own disk image, so writes
# do not reach the cache. A recycled machine's services are removed first, with their volumes, so
# `compose up` creates them anew. Their data is an earlier action's and is discarded, so they are
# stopped at once rather than given the default ten seconds to shut down.
mount_checkpointed_service_data() {
  local checkpoint_mode="$1" checkpointed_service_data="$2" index directory
  docker compose "${DEV_SERVICES_COMPOSE_ARGUMENTS[@]}" stop --timeout 0 "${CHECKPOINTED_SERVICES[@]}" </dev/null
  docker compose "${DEV_SERVICES_COMPOSE_ARGUMENTS[@]}" rm --force --volumes "${CHECKPOINTED_SERVICES[@]}" </dev/null
  if [ "$checkpoint_mode" = restore ]; then
    RULES_QUARKUS_CHECKPOINTED_SERVICE_DATA_DIR=$(realpath -e "$checkpointed_service_data")
    export RULES_QUARKUS_CHECKPOINTED_SERVICE_DATA_DIR
    DEV_SERVICES_COMPOSE_ARGUMENTS+=(--file "$RUNFILES_DIR/$CHECKPOINTED_SERVICE_DATA_COMPOSE_FILE")
    log_dev_services_phase "checkpointed service data bind-mounted from $RULES_QUARKUS_CHECKPOINTED_SERVICE_DATA_DIR: ${CHECKPOINTED_SERVICES[*]}"
  else
    for index in "${!PREBAKED_SERVICES[@]}"; do
      directory=$(realpath -e "$RUNFILES_DIR/${PREBAKED_SERVICE_DIRECTORIES[$index]}")
      export "RULES_QUARKUS_PREBAKED_SERVICE_DATA_$index=$directory"
      log_dev_services_phase "${PREBAKED_SERVICES[$index]} prebaked data bind-mounted from $directory"
    done
    DEV_SERVICES_COMPOSE_ARGUMENTS+=(--file "$RUNFILES_DIR/$PREBAKED_SERVICE_DATA_COMPOSE_FILE")
  fi
}

# Shared clean database shutdown for checkpoint capture and test teardown. Build the Compose
# arguments here: restoring tests start Compose in a background shell, whose variables do not
# propagate back to the launcher. Stopping existing containers only needs the base project file.
stop_checkpointed_service_containers() {
  local service container containers shutdown_started shutdown_state stop_status=0
  local compose_arguments=(--project-name "$RULES_QUARKUS_COMPOSE_PROJECT" --file "$RUNFILES_DIR/$DEV_SERVICES_COMPOSE_FILE" --profile '*')
  if [ "${#CHECKPOINTED_SERVICES[@]}" -eq 0 ]; then
    return 0
  fi
  shutdown_started=$(date -u +%Y-%m-%dT%H:%M:%S.%NZ)
  log_dev_services_phase "checkpoint service shutdown requested: ${CHECKPOINTED_SERVICES[*]}, timeout=120s"
  docker compose "${compose_arguments[@]}" stop --timeout 120 "${CHECKPOINTED_SERVICES[@]}" </dev/null || stop_status=$?
  for service in "${CHECKPOINTED_SERVICES[@]}"; do
    containers=$(docker compose "${compose_arguments[@]}" ps --all --quiet "$service" </dev/null)
    if [ -z "$containers" ]; then
      echo "ERROR: No container found for checkpoint service $service; shutdown cannot be verified." >&2
      return 1
    fi
    for container in $containers; do
      shutdown_state=$(docker inspect --format 'container={{.Id}} status={{.State.Status}} exit_code={{.State.ExitCode}} oom_killed={{.State.OOMKilled}} error={{json .State.Error}} stop_signal={{or (index .Config "StopSignal") "SIGTERM"}} started_at={{.State.StartedAt}} finished_at={{.State.FinishedAt}}' "$container")
      log_dev_services_phase "checkpoint service shutdown state: service=$service, $shutdown_state"
      log_dev_services_phase "checkpoint service shutdown logs: service=$service, since=$shutdown_started"
      docker logs --timestamps --since "$shutdown_started" "$container" </dev/null
      if [ "$(docker inspect --format '{{and (eq .State.Status "exited") (eq (printf "%v" .State.ExitCode) "0") (not .State.OOMKilled) (eq .State.Error "")}}' "$container")" != true ]; then
        echo "ERROR: Checkpoint service $service did not shut down cleanly; its database files must not be saved." >&2
        return 1
      fi
    done
  done
  log_dev_services_phase "checkpoint service shutdown finished: compose_exit_code=$stop_status"
  if [ "$stop_status" -ne 0 ]; then
    return "$stop_status"
  fi
}

# Stops each checkpointed service once its JVM has checkpointed, then saves its modified input
# directory as a declared checkpoint output. This is checkpoint capture, not startup staging.
stop_checkpointed_services() {
  local output="$1" index service
  stop_checkpointed_service_containers
  if [ "${#CHECKPOINTED_SERVICES[@]}" -eq 0 ]; then
    return 0
  fi
  for index in "${!PREBAKED_SERVICES[@]}"; do
    service="${PREBAKED_SERVICES[$index]}"
    mkdir -p "$output/$service"
    cp -a "$RUNFILES_DIR/${PREBAKED_SERVICE_DIRECTORIES[$index]}/." "$output/$service/"
    # A link to a path in the container, such as the link the MySQL image's entrypoint makes on
    # every start from its data directory to its socket, dangles here, and Bazel rejects an output
    # directory holding one.
    find "$output/$service" -xtype l -print -delete
  done
  log_dev_services_phase "checkpointed service data written: ${CHECKPOINTED_SERVICES[*]}, $(du -sh "$output" | cut -f1)"
}

# The JVM has exited before this runs. Stop the containers before releasing their runtime.
# A running container's bind mount keeps BuildBuddy's workspace device busy even
# after the launcher's own mounts are released, which prevents runner recycling.
stop_dev_services() {
  if [ -z "$DEV_SERVICES_COMPOSE_FILE" ]; then
    return 0
  fi
  local stop_status=0
  log_dev_services_phase "test container shutdown requested: $RULES_QUARKUS_COMPOSE_PROJECT"
  stop_checkpointed_service_containers || stop_status=$?
  docker compose --project-name "$RULES_QUARKUS_COMPOSE_PROJECT" \
    --file "$RUNFILES_DIR/$DEV_SERVICES_COMPOSE_FILE" --profile '*' \
    stop --timeout 120 </dev/null || stop_status=$?
  log_dev_services_phase "test container shutdown finished: exit_code=$stop_status"
  return "$stop_status"
}
