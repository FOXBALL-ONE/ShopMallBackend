#!/usr/bin/env bash
set -euo pipefail
umask 077

: "${CNB_REPO:?Set CNB_REPO to the repository path on cnb.cool}"
CNB_AUTH_HEADER=${CNB_AUTH_HEADER:-/etc/shopmall/cnb-release.header}
BACKEND_HEALTH_URL=${BACKEND_HEALTH_URL:-http://127.0.0.1:8080/actuator/health}
BACKEND_STATE_DIR=${BACKEND_STATE_DIR:-/var/lib/shopmall-backend-update}
export BACKEND_DATA_DIR=${BACKEND_DATA_DIR:-/opt/shopmall}
BACKEND_COMPOSE_FILE=${BACKEND_COMPOSE_FILE:-$BACKEND_DATA_DIR/compose.backend.yml}
BACKEND_COMPOSE_PROJECT=${BACKEND_COMPOSE_PROJECT:-shopmall}

image_tag=shopmall/backend:latest
deployed_tag=shopmall/backend:deployed
rollback_tag=shopmall/backend:rollback
compose=(docker compose --env-file /dev/null --project-name "$BACKEND_COMPOSE_PROJECT" --file "$BACKEND_COMPOSE_FILE")
compose_up=(up --detach --no-deps --pull never --force-recreate backend)
api="https://api.cnb.cool/$CNB_REPO/-/releases"
http=(--fail --silent --show-error --location --proto '=https' --proto-redir '=https'
    --connect-timeout 10 --header "@$CNB_AUTH_HEADER")
test -s "$CNB_AUTH_HEADER"
mkdir -p -- "$BACKEND_STATE_DIR"
exec 9>"$BACKEND_STATE_DIR/update.lock"
flock -n 9 || exit 0

get_asset() {
    curl "${http[@]}" --max-time 30 "$api/tags/latest" |
        jq -ce 'select(.tag_name == "latest" and .draft == false)
            | [.assets[] | select(.name == "backend-image.tar")]
            | if length == 1 then .[0] else error("Expected one backend-image.tar attachment") end
            | {id, size, hash_algo, hash_value, updated_at}'
}

wait_healthy() {
    for attempt in {1..30}; do
        if curl --fail --silent --max-time 2 "$BACKEND_HEALTH_URL" |
            jq -e '.status == "UP"' >/dev/null; then
            return 0
        fi
        sleep 2
    done
    return 1
}

asset=$(get_asset)
asset_version=$(printf '%s' "$asset" | sha256sum)
asset_version=${asset_version%% *}
applied_file="$BACKEND_STATE_DIR/applied-asset"
failed_file="$BACKEND_STATE_DIR/failed-asset"
old_container=$("${compose[@]}" ps --all --quiet backend)
old_image=
old_running=false
if [[ -n $old_container ]]; then
    old_state=$(docker container inspect --format '{{.Image}} {{.State.Running}}' "$old_container")
    read -r old_image old_running <<< "$old_state"
else
    old_image=$(docker image inspect --format '{{.Id}}' "$deployed_tag" 2>/dev/null) || old_image=
fi
if [[ $old_running == true && -f "$applied_file" && $(<"$applied_file") == "$asset_version" ]]; then
    exit 0
fi
if [[ -f "$failed_file" && $(<"$failed_file") == "$asset_version" ]]; then
    exit 0
fi

compose_image=$("${compose[@]}" config --images backend)
if [[ $compose_image != "$deployed_tag" ]]; then
    echo "The Compose backend service must use image $deployed_tag" >&2
    exit 1
fi
test -r "$BACKEND_DATA_DIR/.env"
test -d "$BACKEND_DATA_DIR/storage"
test -d "$BACKEND_DATA_DIR/logs"
stage=$(mktemp -d -- "$BACKEND_STATE_DIR/download.XXXXXXXX")
rollback_needed=false
cleanup() {
    local status=$?
    if [[ $rollback_needed == true ]]; then
        if [[ -z $old_image ]]; then
            if "${compose[@]}" rm --stop --force backend && docker image rm "$deployed_tag"; then
                echo 'Removed failed first deployment.' >&2
            else
                echo 'Could not clean up the failed first deployment.' >&2
            fi
        elif docker image tag "$old_image" "$deployed_tag" &&
            "${compose[@]}" "${compose_up[@]}" &&
            wait_healthy; then
            echo "Restored the previous backend image $old_image." >&2
        else
            echo 'Backend rollback failed. Inspect the Compose backend service.' >&2
        fi
    fi
    rm -f -- "$stage/backend-image.tar" "$stage/applied-asset"
    rmdir -- "$stage"
    exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

archive="$stage/backend-image.tar"
curl "${http[@]}" --max-time 600 --output "$archive" "$api/download/latest/backend-image.tar"
expected_size=$(jq -er '.size | select(type == "number" and . > 0)' <<< "$asset")
test "$(stat -c '%s' -- "$archive")" = "$expected_size"
expected_hash=$(jq -r '.hash_value // ""' <<< "$asset")
if [[ -n $expected_hash ]]; then
    hash_algorithm=$(jq -r '.hash_algo // "" | ascii_downcase | gsub("-"; "")' <<< "$asset")
    case "$hash_algorithm" in
        sha256) hash_command=sha256sum ;;
        sha1) hash_command=sha1sum ;;
        md5) hash_command=md5sum ;;
        *) echo "Unsupported attachment hash algorithm: $hash_algorithm" >&2; exit 1 ;;
    esac
    printf '%s  %s\n' "$expected_hash" "$archive" | "$hash_command" --check --status
fi
if [[ $(get_asset) != "$asset" ]]; then
    echo 'The latest release changed during download. Will retry on the next run.' >&2
    exit 1
fi

load_result=$(docker image load --input "$archive")
printf '%s\n' "$load_result"
if [[ $'\n'"$load_result"$'\n' != *$'\n'"Loaded image: $image_tag"$'\n'* ]]; then
    echo "The archive did not load the expected image tag: $image_tag" >&2
    exit 1
fi
new_image=$(docker image inspect --format '{{.Id}}' "$image_tag")
printf '%s\n' "$asset_version" > "$stage/applied-asset"
if [[ $old_running == true && $new_image == "$old_image" ]]; then
    docker image tag "$new_image" "$deployed_tag"
    mv -fT -- "$stage/applied-asset" "$applied_file"
    exit 0
fi

if [[ -n $old_image && $old_image != "$new_image" ]]; then
    docker image tag "$old_image" "$rollback_tag"
fi
docker image tag "$new_image" "$deployed_tag"
rollback_needed=true

if "${compose[@]}" "${compose_up[@]}" && wait_healthy; then
    rollback_needed=false
    mv -fT -- "$stage/applied-asset" "$applied_file"
    rm -f -- "$failed_file"
    echo "Backend updated to $new_image."
    exit 0
fi

printf '%s\n' "$asset_version" > "$failed_file"
echo "Backend update failed for $new_image." >&2
exit 1
