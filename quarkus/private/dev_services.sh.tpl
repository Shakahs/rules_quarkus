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
# The services whose data a test checkpoint saves and a test restoring it starts from, their data
# directories in their containers, and the Compose file that bind-mounts the restored copies.
CHECKPOINTED_SERVICES=(%{checkpointed_services})
CHECKPOINTED_SERVICE_DATA_DIRECTORIES=(%{checkpointed_service_data_directories})
CHECKPOINTED_SERVICE_DATA_COMPOSE_FILE=%{checkpointed_service_data_compose_file}

# UTC with milliseconds, as the Quarkus log and the snapshotter's log time their own lines.
log_dev_services_phase() {
  echo "$(date -u +%Y-%m-%dT%H:%M:%S.%3NZ) $*"
}

# Exports each image's variable: its registry reference, which the container runtime pulls through
# its SOCI snapshotter when a container first asks for it.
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
# own, a developer's, runs them there, pulling with its own registry login. Otherwise this is a
# remote executor's VM: the guest runtime starts Docker with the SOCI snapshotter, or finds the one
# an earlier action started, and logs in with the executor's registry credentials, which Compose
# and Testcontainers then send with their pulls.
start_dev_services_container_runtime() {
  local driver
  driver=$(docker info --format '{{.Driver}}' 2>/dev/null || true)
  if [ -n "$driver" ] && [ "$driver" != soci ]; then
    log_dev_services_phase "Docker runtime: this machine's, storage-driver=$driver"
    return 0
  fi
  RUNFILES_DIR="$RUNFILES_DIR" TEST_TMPDIR="${TEST_TMPDIR:-}" "$RUNFILES_DIR/$DEV_SERVICES_DOCKER_RUNTIME"
  export DOCKER_CONFIG=/root/.docker
}

# Starts the Docker runtime, exports the image variables and starts the Compose project, returning
# once every service is running (`up --wait`). The project outlives the test: the machine's next
# test finds it running, and `compose up` leaves it as it is, or recreates the services whose
# configuration differs.
#
# Arguments, for a test restoring a checkpoint: the checkpoint's directory of service data, and the
# directory its writable copies are made in, which the checkpointed services start from.
start_dev_services() {
  local checkpointed_service_data="${1:-}" restored_service_data="${2:-}"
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
  if [ -n "$checkpointed_service_data" ] && [ "${#CHECKPOINTED_SERVICES[@]}" -gt 0 ]; then
    restore_checkpointed_service_data "$checkpointed_service_data" "$restored_service_data"
  fi
  log_dev_services_phase "Compose project starting: $RULES_QUARKUS_COMPOSE_PROJECT"
  docker compose "${DEV_SERVICES_COMPOSE_ARGUMENTS[@]}" up --detach --wait </dev/null
  log_dev_services_phase "Compose project running: $RULES_QUARKUS_COMPOSE_PROJECT"
}

# Copies each checkpointed service's data out of the checkpoint, which is read-only in the action's
# inputs and which the service writes to, and adds the Compose file that bind-mounts the copies.
# A recycled machine's project may still run these services, from other data: they are removed
# first, with their anonymous volumes, so `compose up` creates them anew.
restore_checkpointed_service_data() {
  local checkpointed_service_data="$1" restored_service_data="$2" service
  docker compose "${DEV_SERVICES_COMPOSE_ARGUMENTS[@]}" rm --stop --force --volumes "${CHECKPOINTED_SERVICES[@]}" </dev/null
  rm -rf "$restored_service_data"
  mkdir -p "$restored_service_data"
  for service in "${CHECKPOINTED_SERVICES[@]}"; do
    cp -r "$checkpointed_service_data/$service" "$restored_service_data/$service"
  done
  chmod -R u+w "$restored_service_data"
  export RULES_QUARKUS_CHECKPOINTED_SERVICE_DATA_DIR="$restored_service_data"
  DEV_SERVICES_COMPOSE_ARGUMENTS+=(--file "$RUNFILES_DIR/$CHECKPOINTED_SERVICE_DATA_COMPOSE_FILE")
  log_dev_services_phase "checkpointed service data restored: ${CHECKPOINTED_SERVICES[*]}, $(du -sh "$restored_service_data" | cut -f1)"
}

# Stops each checkpointed service, which writes out its data, and copies its data directory into
# the directory named: the test checkpoint's output, once its JVM has checkpointed. A stopped
# container's files, its volumes' among them, are still there to copy.
save_checkpointed_service_data() {
  local output="$1" index service
  if [ "${#CHECKPOINTED_SERVICES[@]}" -eq 0 ]; then
    return 0
  fi
  docker compose "${DEV_SERVICES_COMPOSE_ARGUMENTS[@]}" stop --timeout 120 "${CHECKPOINTED_SERVICES[@]}" </dev/null
  mkdir -p "$output"
  for index in "${!CHECKPOINTED_SERVICES[@]}"; do
    service="${CHECKPOINTED_SERVICES[$index]}"
    docker compose "${DEV_SERVICES_COMPOSE_ARGUMENTS[@]}" cp "$service:${CHECKPOINTED_SERVICE_DATA_DIRECTORIES[$index]}" "$output/$service" </dev/null
    # A link to a path in the container, such as the link the MySQL image's entrypoint makes on
    # every start from its data directory to its socket, dangles here, and Bazel rejects an output
    # directory holding one.
    find "$output/$service" -xtype l -print -delete
  done
  log_dev_services_phase "checkpointed service data saved: ${CHECKPOINTED_SERVICES[*]}, $(du -sh "$output" | cut -f1)"
}
