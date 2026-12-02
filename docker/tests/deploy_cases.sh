#!/usr/bin/env bash
# Run by release_test.py in its disposable directory. Docker and HTTP are simulated.
set -euo pipefail
[[ ! -e /etc/shopmall/deploy.env ]] || { echo 'Run on an isolated test host.' >&2; exit 1; }
script=$1
export BACKEND_DATA_DIR="$PWD/data" BACKEND_STATE_DIR="$PWD/state"
revision=0123456789012345678901234567890123456789

flock() { :; }
install() { mkdir -p "${!#}"; }
sleep() { :; }
docker() {
    local last=${!#} service tag mode id
    service=${last#shopmall/}
    service=${service%%:*}
    case "$1 $2" in
        'version --format') echo linux/amd64 ;;
        'image load')
            service=${last%-image.tar}
            [[ $service != adnubFrontend ]] || service=admin-frontend
            echo "Loaded image: shopmall/$service:latest" ;;
        'image inspect') echo "new-$service linux/amd64 $revision" ;;
        'image tag')
            tag=${last##*:}
            printf '%s\n' "$3" > "$model/$service.$tag" ;;
        'image ls')
            if [[ -f $model/$service.deployed ]]; then echo "$(<"$model/$service.deployed")"; fi ;;
        'image rm') rm "$model/$service.deployed" ;;
        'container inspect')
            [[ -f $model/$last.state ]] && echo "$(<"$model/$last.state")" ;;
        'compose --env-file')
            shift
            while [[ $1 == --* ]]; do shift 2; done
            case "$1" in
                config) if [[ $2 == --images ]]; then echo "shopmall/$last:deployed"; fi ;;
                ps) if [[ -f $model/$last.state ]]; then echo "$last"; fi ;;
                rm)
                    if [[ $scenario != failed-remove ]]; then rm -f "$model/$last.state"; fi ;;
                up)
                    mode=running
                    [[ " $* " != *' --no-start '* ]] || mode=created
                    for service in "$@"; do
                        case "$service" in backend|frontend|admin-frontend) ;; *) continue ;; esac
                        id=$(<"$model/$service.deployed")
                        if [[ $scenario == wrong-old && $id == old-backend ]]; then id=wrong; fi
                        if [[ $scenario == failed-up && $id == old-backend ]]; then return 7; fi
                        if [[ $scenario == running-stopped && $id == old-frontend ]]; then mode=running; fi
                        printf '%s %s\n' "$id" "$mode" > "$model/$service.state"
                    done ;;
                *) echo "Unexpected Compose operation $*" >&2; return 9 ;;
            esac ;;
        *) echo "Unexpected Docker operation $*" >&2; return 9 ;;
    esac
}
curl() {
    local body='<div id="__nuxt">' code=200 output= service
    case "${!#}" in
        http://127.0.0.1:8080/actuator/health) service=backend; body='{"status":"UP"}' ;;
        http://127.0.0.1:3000/) service=frontend ;;
        http://127.0.0.1:3001/login) service=admin-frontend ;;
        *) return 9 ;;
    esac
    while [[ $# -gt 0 ]]; do
        if [[ $1 == --output ]]; then output=$2; shift; fi
        shift
    done
    [[ -n $output ]] || return 9
    case "$scenario/$service/$(<"$model/$service.state")" in
        empty/backend/new-*) body='' ;;
        down/backend/new-*) body='{"status":"DOWN","components":{"db":{"status":"UP"}}}' ;;
        redirect/frontend/new-*) code=302 ;;
        blank-page/admin-frontend/new-*) body='proxy default page' ;;
        failed-*/frontend/new-*|wrong-old/frontend/new-*|running-stopped/frontend/new-*) code=503 ;;
        failed-health/backend/old-*) body='{"status":"DOWN"}' ;;
    esac
    printf '%s' "$body" > "$output"
    printf '%s' "$code"
}

if [[ ${2:-} == run ]]; then
    source "$script"
    exit
fi
mkdir -p data/{storage,logs} bundle
printf '%s\n' "$revision" > bundle/REVISION
archives=(backend-image.tar frontend-image.tar adnubFrontend-image.tar)
for file in "${archives[@]}"; do printf '%s' "$file" > "bundle/$file"; done
(cd bundle && sha256sum --binary "${archives[@]}" > SHA256SUMS &&
    tar -czf ../release.tgz REVISION SHA256SUMS "${archives[@]}")

for scenario in success redirect empty down blank-page failed-health wrong-old failed-up failed-remove running-stopped; do
    model="$PWD/$scenario"
    mkdir "$model"
    echo 'old-backend running' > "$model/backend.state"
    echo 'old-frontend exited' > "$model/frontend.state"
    echo old-backend > "$model/backend.deployed"
    # The stopped container and its tag can refer to different images.
    echo alternate > "$model/frontend.deployed"
    if [[ $scenario == empty ]]; then echo retained > "$model/admin-frontend.deployed"; fi
    result=0
    # A fresh bash retains errexit inside the deployment, including the EXIT trap.
    export scenario model
    bash "$0" "$script" run < release.tgz > "$model/log" 2>&1 || result=$?
    expected=1
    case "$scenario" in success) expected=0 ;; failed-*|wrong-old|running-stopped) expected=2 ;; esac
    if [[ $result != "$expected" ]]; then cat "$model/log"; echo "$scenario: got $result, expected $expected"; exit 1; fi
    case "$expected" in
        0)
            for service in backend frontend admin-frontend; do
                [[ $(<"$model/$service.state") == "new-$service running" ]]
            done ;;
        1)
            grep -q 'Restored the previous' "$model/log"
            [[ $(<"$model/backend.state") == 'old-backend running' ]]
            [[ $(<"$model/frontend.state") == 'old-frontend created' ]]
            [[ $(<"$model/frontend.deployed") == alternate && ! -f $model/admin-frontend.state ]]
            if [[ $scenario == empty ]]; then
                [[ $(<"$model/admin-frontend.deployed") == retained ]]
            else
                [[ ! -f $model/admin-frontend.deployed ]]
            fi ;;
        2)
            grep -q 'Rollback failed' "$model/log"
            if grep -q 'Restored the previous' "$model/log"; then exit 1; fi ;;
    esac
    echo "PASS deploy $scenario"
done
