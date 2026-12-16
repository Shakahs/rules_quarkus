# The container services of a Quarkus application's tests and dev mode (quarkus_dev_services.bzl),
# sourced by the test launchers and the dev launcher, whose RUNFILES_DIR names their runfiles tree.

# Each image the services start, by the variable naming it to the Compose file and the
# application's configuration, and the file holding its digest.
DEV_SERVICE_IMAGE_VARIABLES=(%{image_variables})
DEV_SERVICE_IMAGE_DIGESTS=(%{image_digests})
DEV_SERVICE_IMAGE_REPOSITORY=%{image_repository}
# Each image's loader into dev mode's container runtime, in the order of the variables.
DEV_SERVICE_IMAGE_LOADERS=(%{image_loaders})
# The Compose project the tests start: its file, profiles, the prefix of its name and the images
# whose digests complete it.
DEV_SERVICES_COMPOSE_FILE=%{compose_file}
DEV_SERVICES_COMPOSE_PROFILES=(%{compose_profiles})
DEV_SERVICES_COMPOSE_PROJECT=%{compose_project}
DEV_SERVICES_COMPOSE_PROJECT_IMAGES=(%{compose_project_images})
# The Compose services whose logs each test action saves among its outputs.
DEV_SERVICES_LOGGED_SERVICES=(%{logged_services})
DEV_SERVICES_DOCKER_RUNTIME=%{docker_runtime}
DEV_SERVICES_CONTAINER_STORE=%{container_store}
DEV_SERVICES_CONTAINER_STORE_METADATA=%{container_store_metadata}
# The services that start from declared prebaked data directories, those directories, and the
# Compose file mounting them directly.
PREBAKED_SERVICES=(%{prebaked_services})
PREBAKED_SERVICE_DIRECTORIES=(%{prebaked_service_directories})
# Each prebaked directory's content digest, in the order of the services.
PREBAKED_SERVICE_DIGESTS=(%{prebaked_service_digests})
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

# Dev mode's images, on this machine's container runtime. Each image's loader loads it under the tag
# `<repository>:<digest hex>`, which the image's variable names: a runtime without containerd's
# image store, such as Podman or Docker's classic storage, rewrites the manifest on load, so the
# image's digest no longer names it there (rules_img issue #76). Without loaders, the variables
# name the images by digest, for the runtime to pull.
load_dev_service_images() {
  if [ "${#DEV_SERVICE_IMAGE_LOADERS[@]}" -eq 0 ]; then
    export_dev_service_images
    return 0
  fi
  local index digest
  for index in "${!DEV_SERVICE_IMAGE_VARIABLES[@]}"; do
    digest=$(<"$RUNFILES_DIR/${DEV_SERVICE_IMAGE_DIGESTS[$index]}")
    RUNFILES_DIR="$RUNFILES_DIR" "$RUNFILES_DIR/${DEV_SERVICE_IMAGE_LOADERS[$index]}"
    export "${DEV_SERVICE_IMAGE_VARIABLES[$index]}=$DEV_SERVICE_IMAGE_REPOSITORY:${digest#sha256:}"
  done
}

# With a Compose file, exports the Compose project's name in RULES_QUARKUS_COMPOSE_PROJECT, by
# which the application's test profile finds the project: its prefix, then 16 hex digits of each
# of its images' digests, so a project of other images is another project. Dev mode's continuous
# tests run under the test profile too. Both image names end in the digest's 64 hex digits.
export_dev_service_compose_project() {
  if [ -z "$DEV_SERVICES_COMPOSE_FILE" ]; then
    return 0
  fi
  local name="$DEV_SERVICES_COMPOSE_PROJECT" variable reference
  for variable in "${DEV_SERVICES_COMPOSE_PROJECT_IMAGES[@]}"; do
    reference="${!variable}"
    name+="${reference: -64:16}"
  done
  export RULES_QUARKUS_COMPOSE_PROJECT="$name"
}

# The tests' image variables and Compose project.
export_dev_service_variables() {
  export_dev_service_images
  export_dev_service_compose_project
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
# Argument: `retained` stages the prebaked inputs once outside the workspace and reuses running
# services. Without it, the prebaked inputs are bind-mounted directly.
start_dev_services() {
  local start_mode="${1:-}"
  if [ "$start_mode" = retained ]; then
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
  DEV_SERVICES_COMPOSE_ARGUMENTS=(--project-name "$RULES_QUARKUS_COMPOSE_PROJECT" --file "$RUNFILES_DIR/$DEV_SERVICES_COMPOSE_FILE")
  for profile in "${DEV_SERVICES_COMPOSE_PROFILES[@]}"; do
    DEV_SERVICES_COMPOSE_ARGUMENTS+=(--profile "$profile")
  done
  if [ "$start_mode" = retained ]; then
    discard_unusable_retained_services
    local replaced="${RETAINED_DEV_SERVICES_REPLACED:-false}" startup_status=0
    start_dev_services_compose_project retained || startup_status=$?
    if [ "$startup_status" -ne 0 ]; then
      # A machine resumed from a snapshot can stall a server it retained running long enough for the
      # server's own watchdog to abort it (SQL Server's non-yielding scheduler assertion) as the action
      # starts, after it was judged reusable. It is discarded as any crashed server is, and the project
      # is started once more from this action's prebaked data.
      discard_unusable_retained_services
      if [ "${RETAINED_DEV_SERVICES_REPLACED:-false}" != true ]; then
        return "$startup_status"
      fi
      log_dev_services_phase "a retained service stopped as the action started; starting the project anew"
      start_dev_services_compose_project retained || return $?
    fi
    if [ "$replaced" = true ]; then
      RETAINED_DEV_SERVICES_REPLACED=true
    fi
    export RETAINED_DEV_SERVICES_REPLACED
    return 0
  fi
  start_dev_services_compose_project
}

# Starts the Compose project on the prebaked data and, retained, waits until every service is ready.
start_dev_services_compose_project() {
  local start_mode="${1:-}"
  local pull_arguments=()
  if [ -n "$DEV_SERVICES_CONTAINER_STORE" ]; then
    pull_arguments=(--pull never)
  fi
  if [ "${#PREBAKED_SERVICES[@]}" -gt 0 ]; then
    if [ "$start_mode" = retained ]; then
      local index service directory
      for index in "${!PREBAKED_SERVICES[@]}"; do
        service="${PREBAKED_SERVICES[$index]}"
        directory="$RETAINED_DEV_SERVICES_DIR/$service"
        if [ ! -d "$directory" ]; then
          # Copied whole or not at all: an action ended mid-copy leaves only the partial copy.
          rm -rf "$directory.partial"
          mkdir -p "$directory.partial"
          cp -a "$RUNFILES_DIR/${PREBAKED_SERVICE_DIRECTORIES[$index]}/." "$directory.partial/"
          cp "$RUNFILES_DIR/${PREBAKED_SERVICE_DIGESTS[$index]}" "$directory.digest"
          mv "$directory.partial" "$directory"
          log_dev_services_phase "$service prebaked data copied to $directory"
        fi
        export "RULES_QUARKUS_PREBAKED_SERVICE_DATA_$index=$directory"
      done
      if [[ " ${DEV_SERVICES_COMPOSE_ARGUMENTS[*]} " != *" $RUNFILES_DIR/$PREBAKED_SERVICE_DATA_COMPOSE_FILE "* ]]; then
        DEV_SERVICES_COMPOSE_ARGUMENTS+=(--file "$RUNFILES_DIR/$PREBAKED_SERVICE_DATA_COMPOSE_FILE")
      fi
    else
      mount_prebaked_service_data
    fi
  fi
  log_dev_services_phase "Compose project starting: $RULES_QUARKUS_COMPOSE_PROJECT"
  local startup_status=0
  docker compose "${DEV_SERVICES_COMPOSE_ARGUMENTS[@]}" up --detach --wait "${pull_arguments[@]}" </dev/null || startup_status=$?
  if [ "$startup_status" -ne 0 ]; then
    log_dev_services_phase "ERROR: Compose project $RULES_QUARKUS_COMPOSE_PROJECT failed to start (exit $startup_status)"
    save_dev_service_logs
    return "$startup_status"
  fi
  if [ "$start_mode" = retained ]; then
    local container
    for container in $(docker compose "${DEV_SERVICES_COMPOSE_ARGUMENTS[@]}" ps --quiet </dev/null); do
      docker inspect --format 'retained service: {{index .Config.Labels "com.docker.compose.service"}} container={{.Id}} started_at={{.State.StartedAt}}' "$container"
    done
    # The runtime's runfiles synchronization that follows copies about a gigabyte on every
    # processor; a database still starting beside it can miss its own startup deadlines (SQL
    # Server's "Failed to load LSA" exit) and leave Quarkus starting containers of its own in its
    # place. Services are ready before the copy begins. A service that exits before it is ready is
    # started once more, and one that exits again, or dies after it is ready, fails this start.
    await_dev_service_readiness_logs || return $?
  fi
  log_dev_services_phase "Compose project running: $RULES_QUARKUS_COMPOSE_PROJECT"
}

# A retained service is reused only while it is the one an earlier action left running: its
# container still running and never restarted, and, for a prebaked service, its data copied from
# this action's prebaked directory. Any other container is removed with its volumes, and a
# prebaked service's data is discarded unless its container is reused, so the service starts anew
# from this action's prebaked directory: a server that crashed, or stopped without the action that
# ran it, leaves data no later action may start from. RETAINED_DEV_SERVICES_REPLACED tells the
# resident launcher that a service it reused is gone, so a retained runtime must not be reused
# either: its application connected to, and migrated, the service that was replaced.
discard_unusable_retained_services() {
  local container service state index directory
  local -A discarded=() reusable=()
  RETAINED_DEV_SERVICES_REPLACED=false
  for index in "${!PREBAKED_SERVICES[@]}"; do
    service="${PREBAKED_SERVICES[$index]}"
    directory="$RETAINED_DEV_SERVICES_DIR/$service"
    if [ -d "$directory" ] && ! cmp --silent "$RUNFILES_DIR/${PREBAKED_SERVICE_DIGESTS[$index]}" "$directory.digest"; then
      log_dev_services_phase "retained $service data was copied from other prebaked data"
      discarded[$service]=1
    fi
  done
  for container in $(docker compose --project-name "$RULES_QUARKUS_COMPOSE_PROJECT" \
    --file "$RUNFILES_DIR/$DEV_SERVICES_COMPOSE_FILE" --profile '*' ps --all --quiet </dev/null); do
    service=$(docker inspect --format '{{index .Config.Labels "com.docker.compose.service"}}' "$container")
    state=$(docker inspect --format '{{.State.Status}} restarts={{.RestartCount}} exit={{.State.ExitCode}}' "$container")
    if [ "$state" = "running restarts=0 exit=0" ] && [ -z "${discarded[$service]:-}" ]; then
      reusable[$service]=1
      continue
    fi
    log_dev_services_phase "retained $service discarded: container=$container $state"
    docker rm --force --volumes "$container" >/dev/null </dev/null
    discarded[$service]=1
    RETAINED_DEV_SERVICES_REPLACED=true
  done
  for index in "${!PREBAKED_SERVICES[@]}"; do
    service="${PREBAKED_SERVICES[$index]}"
    directory="$RETAINED_DEV_SERVICES_DIR/$service"
    if [ -d "$directory" ] && [ -z "${reusable[$service]:-}" ]; then
      log_dev_services_phase "retained $service data discarded: no running container of it to reuse"
      rm -rf "$directory" "$directory.digest"
      RETAINED_DEV_SERVICES_REPLACED=true
    fi
  done
  rm -rf "$RETAINED_DEV_SERVICES_DIR"/*.partial
  export RETAINED_DEV_SERVICES_REPLACED
}

# Saves the logs of the `logged_services` among the test action's undeclared outputs, as
# dev-services/<service>.log: every line the service's container printed since it started, a
# retained container's earlier actions included, and a container that has since exited too. Bazel
# uploads them with the action's results whatever its outcome.
save_dev_service_logs() {
  if [ -z "$DEV_SERVICES_COMPOSE_FILE" ] || [ -z "${TEST_UNDECLARED_OUTPUTS_DIR:-}" ] ||
    [ "${#DEV_SERVICES_LOGGED_SERVICES[@]}" -eq 0 ]; then
    return 0
  fi
  local directory="$TEST_UNDECLARED_OUTPUTS_DIR/dev-services" service
  mkdir -p "$directory"
  for service in "${DEV_SERVICES_LOGGED_SERVICES[@]}"; do
    if ! docker compose "${DEV_SERVICES_COMPOSE_ARGUMENTS[@]}" logs --no-color --timestamps "$service" \
      >"$directory/$service.log" 2>&1 </dev/null; then
      log_dev_services_phase "the logs of $service could not be saved: $directory/$service.log"
    fi
  done
}

# Checks Compose services, including containers that have already stopped. For services with an
# io.quarkus.devservices.compose.wait_for.logs label, waits for a whole line matching the label's
# regular expression. `up --wait` can return as soon as a service without a healthcheck is running.
await_dev_service_readiness_logs() {
  local containers container pattern service status log_stream log_stream_pid matched attempt
  containers=$(docker compose "${DEV_SERVICES_COMPOSE_ARGUMENTS[@]}" ps --all --quiet --orphans=false </dev/null) || return $?
  for container in $containers; do
    service=$(docker inspect --format '{{index .Config.Labels "com.docker.compose.service"}}' "$container") || return $?
    pattern=$(docker inspect --format '{{index .Config.Labels "io.quarkus.devservices.compose.wait_for.logs"}}' "$container") || return $?
    if [ -n "$pattern" ]; then
      for attempt in first last; do
        log_dev_services_phase "waiting for $service to log a line matching $pattern"
        # The follower is the process substitution's own process, so the wait can stop it.
        exec {log_stream}< <(exec docker logs --follow "$container" 2>&1 </dev/null)
        log_stream_pid=$!
        matched=true
        grep --max-count=1 --extended-regexp --line-regexp -- "$pattern" <&"$log_stream" || matched=false
        kill "$log_stream_pid" 2>/dev/null || true
        exec {log_stream}<&-
        status=$(docker inspect --format '{{.State.Status}} exit={{.State.ExitCode}}' "$container") || return $?
        if [ "$matched" = true ] || [ "$attempt" = last ] || [ "${status%% *}" != exited ]; then
          break
        fi
        # A machine resumed from a snapshot in BuildBuddy's cache fetches each page of its memory the first time
        # it is touched, which made the guest kernel's share of a cold SQL Server start 15-45 s, against about
        # 5 s of the server's own work, and the server sometimes exits at its own loader's deadline ("Failed to
        # load LSA") before it opens a database file. Started again, its memory is already there. The container
        # is started once more, keeping its data; `docker start` is not a restart policy's restart, so a later
        # action still reuses it.
        log_dev_services_phase "$service exited before it was ready ($status); starting it once more"
        docker start "$container" >/dev/null </dev/null || return $?
      done
      if [ "$matched" = false ]; then
        log_dev_services_phase "ERROR: $service's log ended without a line matching $pattern"
        docker logs "$container" </dev/null || true
        save_dev_service_logs
        return 1
      fi
    fi
    status=$(docker inspect --format '{{.State.Status}}' "$container") || return $?
    if [ "$status" != running ]; then
      log_dev_services_phase "ERROR: $service stopped before the runtime was ready (state $status)"
      docker logs "$container" </dev/null || true
      save_dev_service_logs
      return 1
    fi
    if [ -n "$pattern" ]; then
      log_dev_services_phase "$service ready"
    fi
  done
}

# Mounts each service's declared prebaked directory directly from Bazel inputs. A Firecracker
# action's inputs are its own disk image, so writes do not reach the cache. A recycled machine's
# services are removed first, with their volumes, so `compose up` creates them anew. Their data is
# an earlier action's and is discarded, so they are stopped at once rather than given the default
# ten seconds to shut down.
mount_prebaked_service_data() {
  local index directory
  docker compose "${DEV_SERVICES_COMPOSE_ARGUMENTS[@]}" stop --timeout 0 "${PREBAKED_SERVICES[@]}" </dev/null
  docker compose "${DEV_SERVICES_COMPOSE_ARGUMENTS[@]}" rm --force --volumes "${PREBAKED_SERVICES[@]}" </dev/null
  for index in "${!PREBAKED_SERVICES[@]}"; do
    directory=$(realpath -e "$RUNFILES_DIR/${PREBAKED_SERVICE_DIRECTORIES[$index]}")
    export "RULES_QUARKUS_PREBAKED_SERVICE_DATA_$index=$directory"
    log_dev_services_phase "${PREBAKED_SERVICES[$index]} prebaked data bind-mounted from $directory"
  done
  DEV_SERVICES_COMPOSE_ARGUMENTS+=(--file "$RUNFILES_DIR/$PREBAKED_SERVICE_DATA_COMPOSE_FILE")
}

# Stops the named services' containers and verifies each database shut down cleanly before its
# data directory is released. Stopping existing containers only needs the base project file.
stop_prebaked_service_containers() {
  local service container containers shutdown_started shutdown_state stop_status=0
  local compose_arguments=(--project-name "$RULES_QUARKUS_COMPOSE_PROJECT" --file "$RUNFILES_DIR/$DEV_SERVICES_COMPOSE_FILE" --profile '*')
  if [ "$#" -eq 0 ]; then
    return 0
  fi
  shutdown_started=$(date -u +%Y-%m-%dT%H:%M:%S.%NZ)
  log_dev_services_phase "prebaked service shutdown requested: $*, timeout=120s"
  docker compose "${compose_arguments[@]}" stop --timeout 120 "$@" </dev/null || stop_status=$?
  for service in "$@"; do
    containers=$(docker compose "${compose_arguments[@]}" ps --all --quiet "$service" </dev/null)
    if [ -z "$containers" ]; then
      echo "ERROR: No container found for prebaked service $service; shutdown cannot be verified." >&2
      return 1
    fi
    for container in $containers; do
      shutdown_state=$(docker inspect --format 'container={{.Id}} status={{.State.Status}} exit_code={{.State.ExitCode}} oom_killed={{.State.OOMKilled}} error={{json .State.Error}} stop_signal={{or (index .Config "StopSignal") "SIGTERM"}} started_at={{.State.StartedAt}} finished_at={{.State.FinishedAt}}' "$container")
      log_dev_services_phase "prebaked service shutdown state: service=$service, $shutdown_state"
      log_dev_services_phase "prebaked service shutdown logs: service=$service, since=$shutdown_started"
      docker logs --timestamps --since "$shutdown_started" "$container" </dev/null
      if [ "$(docker inspect --format '{{and (eq .State.Status "exited") (eq (printf "%v" .State.ExitCode) "0") (not .State.OOMKilled) (eq .State.Error "")}}' "$container")" != true ]; then
        echo "ERROR: Prebaked service $service did not shut down cleanly." >&2
        return 1
      fi
    done
  done
  log_dev_services_phase "prebaked service shutdown finished: compose_exit_code=$stop_status"
  if [ "$stop_status" -ne 0 ]; then
    return "$stop_status"
  fi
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
  stop_prebaked_service_containers "${PREBAKED_SERVICES[@]}" || stop_status=$?
  docker compose --project-name "$RULES_QUARKUS_COMPOSE_PROJECT" \
    --file "$RUNFILES_DIR/$DEV_SERVICES_COMPOSE_FILE" --profile '*' \
    stop --timeout 120 </dev/null || stop_status=$?
  log_dev_services_phase "test container shutdown finished: exit_code=$stop_status"
  return "$stop_status"
}
