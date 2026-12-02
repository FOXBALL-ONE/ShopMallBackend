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
declare -A new_images previous_images previous_states previous_tags
declare -A health_urls=(
    [backend]="${BACKEND_HEALTH_URL:-http://127.0.0.1:8080/actuator/health}"
    [frontend]="http://127.0.0.1:${FRONTEND_PORT:-3000}/"
    [admin-frontend]="http://127.0.0.1:${ADMIN_FRONTEND_PORT:-3001}/login"
)

install -d -m 0700 -- "$state_dir"
exec 9>"$state_dir/update.lock"
flock -w 30 9
"${compose[@]}" config --quiet
command -v python3 >/dev/null
test -d "$data_dir/storage"
test -d "$data_dir/logs"

stage=$(mktemp -d -- "$state_dir/deploy.XXXXXXXX")
rollback_needed=false
# Match one Compose container, its actual image ID, and its runtime state.
service_state() {
    local container
    container=$("${compose[@]}" ps --all --quiet "$1") || return 1
    if [[ -z $container ]]; then
        printf '%s\n' absent
    elif [[ $container != *$'\n'* ]]; then
        docker container inspect --format '{{.Image}} {{.State.Status}}' "$container"
    else
        echo "Expected one $1 container." >&2
        return 1
    fi
}

wait_healthy() {
    local service=$1 image=$2 attempt code state url=${health_urls[$1]}
    for attempt in {1..30}; do
        if state=$(service_state "$service") && [[ $state == "$image running" ]] &&
            code=$(curl --silent --show-error --max-time 3 --output "$stage/probe" \
                --write-out '%{http_code}' "$url" 2>/dev/null) && [[ $code == 200 ]]; then
            if [[ $service == backend ]]; then
                if python3 -c 'import json, sys; sys.exit(json.load(sys.stdin).get("status") != "UP")' \
                    < "$stage/probe" 2>/dev/null; then return 0; fi
            elif grep -Fq 'id="__nuxt"' "$stage/probe"; then
                return 0
            fi
        fi
        sleep 2
    done
    echo "$service failed its health check at $url (expected image $image)." >&2
    return 1
}

restore_service() {
    local service=$1 old_image=${previous_images[$1]} state=${previous_states[$1]}
    local deployed="shopmall/$service:deployed" actual tag
    case "$state" in
        absent)
            "${compose[@]}" rm --stop --force "$service" || return 1
            actual=$(service_state "$service") && [[ $actual == absent ]] || return 1
            ;;
        running|exited|created)
            docker image tag "$old_image" "$deployed" || return 1
            if [[ $state == running ]]; then
                "${compose[@]}" up --detach --force-recreate --no-deps --pull never "$service" || return 1
                wait_healthy "$service" "$old_image" || return 1
            else
                "${compose[@]}" up --no-start --force-recreate --no-deps --pull never "$service" || return 1
                actual=$(service_state "$service") || return 1
                [[ $actual == "$old_image created" || $actual == "$old_image exited" ]] || return 1
            fi
            ;;
    esac
    # A stopped/absent service may have had a different deployed tag, or none.
    tag=$(docker image ls --quiet --no-trunc "$deployed") || return 1
    if [[ $tag != "${previous_tags[$service]}" ]]; then
        if [[ -n ${previous_tags[$service]} ]]; then
            docker image tag "${previous_tags[$service]}" "$deployed" || return 1
        else
            docker image rm "$deployed" || return 1
        fi
    fi
    tag=$(docker image ls --quiet --no-trunc "$deployed") && [[ $tag == "${previous_tags[$service]}" ]]
}

cleanup() {
    local status=$? rollback_failed=false service
    trap - EXIT
    trap '' INT TERM HUP
    set +e
    if [[ $rollback_needed == true ]]; then
        for service in "${services[@]}"; do
            if ! restore_service "$service"; then
                echo "Failed to restore or verify $service." >&2
                rollback_failed=true
            fi
        done
        if [[ $rollback_failed == true ]]; then
            echo 'Rollback failed. Inspect the Compose services.' >&2
            status=2
        else
            echo 'Restored the previous Compose state.' >&2
        fi
    fi
    cd /
    rm -f -- "$stage/probe" "$stage/previous-state.tsv" "$stage/REVISION" "$stage/SHA256SUMS" "${archives[@]/#/$stage/}"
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
    configured_image=$("${compose[@]}" config --images "$service")
    [[ $configured_image == "$image:deployed" ]] || { echo "Unexpected Compose image for $service." >&2; exit 1; }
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
    previous_tags[$service]=$(docker image ls --quiet --no-trunc "$image:deployed")
    old_state=$(service_state "$service")
    previous_images[$service]=''
    previous_states[$service]=absent
    if [[ $old_state != absent ]]; then
        read -r old_image old_status <<< "$old_state"
        case "$old_status" in
            running|exited|created) ;;
            *) echo "Cannot snapshot $service in state $old_status." >&2; exit 1 ;;
        esac
        docker image tag "$old_image" "$image:rollback"
        previous_images[$service]=$old_image
        previous_states[$service]=$old_status
    fi
    printf '%s\t%s\t%s\t%s\n' "$service" "${previous_states[$service]}" \
        "${previous_images[$service]:--}" "${previous_tags[$service]:--}" >> "$stage/previous-state.tsv"
done

mv -- "$stage/previous-state.tsv" "$state_dir/previous-state.tsv"
rollback_needed=true
for service in "${services[@]}"; do
    docker image tag "${new_images[$service]}" "shopmall/$service:deployed"
done
"${compose[@]}" up --detach --no-deps --pull never "${services[@]}"

for service in "${services[@]}"; do
    wait_healthy "$service" "${new_images[$service]}"
done
rollback_needed=false
printf 'Deployed ShopMall revision %s.\n' "$revision"
