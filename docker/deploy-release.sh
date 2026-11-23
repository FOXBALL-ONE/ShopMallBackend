#!/usr/bin/env bash
set -euo pipefail
umask 077

if [[ -f /etc/shopmall/deploy.env ]]; then
    set -a
    source /etc/shopmall/deploy.env
    set +a
fi

data_dir=${BACKEND_DATA_DIR:-/opt/shopmall}
state_dir=${BACKEND_STATE_DIR:-/var/lib/shopmall-backend-update}
compose=(docker compose --env-file /dev/null
    --project-name "${BACKEND_COMPOSE_PROJECT:-shopmall}"
    --file "$data_dir/compose.backend.yml" --file "$data_dir/compose.frontends.yml")
services=(backend frontend admin-frontend)
archives=(backend-image.tar frontend-image.tar adnubFrontend-image.tar)
declare -A new_images previous_images previous_states

install -d -m 0700 -- "$state_dir"
exec 9>"$state_dir/update.lock"
flock -w 30 9
"${compose[@]}" config --quiet
test -d "$data_dir/storage"
test -d "$data_dir/logs"

stage=$(mktemp -d -- "$state_dir/deploy.XXXXXXXX")
rollback_needed=false
cleanup() {
    local status=$? rollback_failed=false service
    local -a running=() stopped=() absent=()
    trap - EXIT
    trap '' INT TERM HUP
    set +e
    if [[ $rollback_needed == true ]]; then
        for service in "${services[@]}"; do
            if [[ -n ${previous_images[$service]} ]]; then
                docker image tag "${previous_images[$service]}" "shopmall/$service:deployed" || rollback_failed=true
                if [[ ${previous_states[$service]} == true ]]; then
                    running+=("$service")
                else
                    stopped+=("$service")
                fi
            else
                absent+=("$service")
            fi
        done
        if [[ ${#absent[@]} -gt 0 ]]; then
            "${compose[@]}" rm --stop --force "${absent[@]}" || rollback_failed=true
        fi
        if [[ ${#stopped[@]} -gt 0 ]]; then
            "${compose[@]}" stop "${stopped[@]}" || rollback_failed=true
            "${compose[@]}" up --no-start --no-deps --pull never "${stopped[@]}" || rollback_failed=true
        fi
        if [[ ${#running[@]} -gt 0 ]]; then
            "${compose[@]}" up --detach --no-deps --pull never "${running[@]}" || rollback_failed=true
        fi
        if [[ $rollback_failed == true ]]; then
            echo 'Rollback failed. Inspect the ShopMall Compose services.' >&2
        else
            echo 'Restored the previous ShopMall Compose state.' >&2
        fi
    fi
    cd /
    rm -f -- "$stage/REVISION" "$stage/SHA256SUMS" "${archives[@]/#/$stage/}"
    rmdir -- "$stage"
    exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

tar --extract --gzip --no-same-owner --no-same-permissions --directory "$stage" \
    --file - -- REVISION SHA256SUMS "${archives[@]}"
cd -- "$stage"
for file in REVISION SHA256SUMS "${archives[@]}"; do
    test -f "$file" && test ! -L "$file" || exit 1
done
revision=$(<REVISION)
if ! [[ $revision =~ ^[0-9a-f]{40}$ && $(sha256sum --binary "${archives[@]}") == "$(<SHA256SUMS)" ]]; then
    echo 'The release revision or archive checksums are invalid.' >&2
    exit 1
fi
platform=$(docker version --format '{{.Server.Os}}/{{.Server.Arch}}')

for index in "${!services[@]}"; do
    service=${services[$index]}
    image="shopmall/$service"
    load_result=$(docker image load --input "${archives[$index]}")
    printf '%s\n' "$load_result"
    if [[ $'\n'"$load_result"$'\n' != *$'\n'"Loaded image: $image:latest"$'\n'* ]]; then
        echo "The archive did not load the expected image tag $image:latest." >&2
        exit 1
    fi
    metadata=$(docker image inspect --format '{{.Id}} {{.Os}}/{{.Architecture}} {{index .Config.Labels "org.opencontainers.image.revision"}}' "$image:latest")
    read -r image_id image_platform image_revision <<< "$metadata"
    if [[ $image_platform != "$platform" || $image_revision != "$revision" ]]; then
        echo "$image does not match deployment platform $platform or revision $revision." >&2
        exit 1
    fi
    new_images[$service]=$image_id
    previous_images[$service]=''
    previous_states[$service]=''
    old_container=$("${compose[@]}" ps --all --quiet "$service")
    if [[ -n $old_container ]]; then
        old_state=$(docker container inspect --format '{{.Image}} {{.State.Running}}' "$old_container")
        read -r old_image old_running <<< "$old_state"
        docker image tag "$old_image" "$image:rollback"
        previous_images[$service]=$old_image
        previous_states[$service]=$old_running
    fi
done

rollback_needed=true
for service in "${services[@]}"; do
    docker image tag "${new_images[$service]}" "shopmall/$service:deployed"
done
"${compose[@]}" up --detach --no-deps --pull never "${services[@]}"

wait_healthy() {
    local service=$1 url=$2 attempt container state
    for attempt in {1..30}; do
        container=$("${compose[@]}" ps --quiet "$service") || return 1
        if [[ -n $container ]] &&
            state=$(docker container inspect --format '{{.Image}} {{.State.Running}}' "$container") &&
            [[ $state == "${new_images[$service]} true" ]]; then
            if [[ $service == backend ]]; then
                if curl -fsS --max-time 3 "$url" 2>/dev/null | jq -e '.status == "UP"' >/dev/null; then
                    return 0
                fi
            elif curl -fsS --max-time 3 --output /dev/null "$url" 2>/dev/null; then
                return 0
            fi
        fi
        sleep 2
    done
    echo "$service did not become healthy at $url." >&2
    return 1
}

wait_healthy backend "${BACKEND_HEALTH_URL:-http://127.0.0.1:8080/actuator/health}"
wait_healthy frontend "http://127.0.0.1:${FRONTEND_PORT:-3000}/"
wait_healthy admin-frontend "http://127.0.0.1:${ADMIN_FRONTEND_PORT:-3001}/"
rollback_needed=false
printf 'Deployed ShopMall revision %s.\n' "$revision"
