#!/usr/bin/env bash
set -euo pipefail
umask 077

[[ $# -eq 3 ]] || { echo 'Usage: deploy-app.sh DEPLOY_ROOT BUNDLE_DIR IMAGE_REF' >&2; exit 2; }
deploy_root=$1
bundle=$2
image=$3
docker_bin=${DOCKER_BIN:-docker}
[[ "$deploy_root" = /*/sadari && ! -L "$deploy_root" && "$bundle" = /* && ! -L "$bundle" ]] || exit 2
[[ "$image" =~ ^sha256:[a-f0-9]{64}$ || "$image" =~ ^ghcr\.io/[a-z0-9_.-]+/[a-z0-9_.-]+:[a-f0-9]{40}$ ]] || exit 2
cd -- "$deploy_root"
[[ "$PWD" = "$(pwd -P)" ]] || exit 2
lock="$PWD/.app-deploy.lock"
mkdir "$lock" 2>/dev/null || { echo 'Deployment locked; inspect the current deployment before retrying.' >&2; exit 1; }
backup=
changed=false
previous=

permission() {
  if [[ $(uname -s) = Darwin ]]; then stat -f '%Lp' "$1"; else stat -c '%a' "$1"; fi
}

compose() {
  "$docker_bin" compose --project-name sadari --project-directory "$PWD" --env-file .env -f docker-compose.yml "$@"
}

collector_enabled() {
  [[ $("$docker_bin" inspect --format '{{range .Config.Env}}{{if eq . "AEGIS_COLLECTOR_ENABLED=true"}}enabled{{end}}{{end}}' sadari-app 2>/dev/null) = enabled ]]
}

healthy() {
  local expected=$1 port status
  [[ $("$docker_bin" inspect --format '{{.Image}}' sadari-app 2>/dev/null) = "$expected" ]] || return 1
  collector_enabled || return 1
  port=$("$docker_bin" inspect --format '{{(index (index .NetworkSettings.Ports "8080/tcp") 0).HostPort}}' sadari-app 2>/dev/null) || return 1
  [[ "$port" =~ ^[0-9]{1,5}$ ]] || return 1
  for attempt in {1..24}; do
    status=$(curl --connect-timeout 2 --max-time 5 --silent --output /dev/null \
      --write-out '%{http_code}' "http://127.0.0.1:$port/" 2>/dev/null) || status=000
    [[ "$status" = 200 ]] && return 0
    sleep 5
  done
  return 1
}

finish() {
  local result=$?
  trap - EXIT INT TERM
  if [[ "$result" -ne 0 && "$changed" = true ]]; then
    echo 'Deployment failed; restoring the previous files and immutable image.' >&2
    if cp -p "$backup/.env" .env \
      && cp -p "$backup/docker-compose.yml" docker-compose.yml \
      && cp -p "$backup/app.env" secrets/app.env \
      && cp -p "$backup/firebase-service-account.json" secrets/firebase-service-account.json \
      && APP_IMAGE="$previous" "$docker_bin" compose --project-name sadari --project-directory "$PWD" \
        --env-file .env -f docker-compose.yml -f "$backup/collector.compose.yml" \
        up -d --no-deps --no-build --pull never app >/dev/null 2>&1 \
      && healthy "$previous"; then
      echo 'Previous collector deployment restored.' >&2
    else
      echo 'ROLLBACK FAILED: inspect the app and the private deployment backup.' >&2
    fi
  fi
  rmdir "$lock" 2>/dev/null || true
  exit "$result"
}
trap finish EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

[[ -d secrets && ! -L secrets && $(permission secrets) = 700 ]] || exit 1
collector=secrets/aegis-collector.env
[[ -f "$collector" && ! -L "$collector" && $(permission "$collector") = 600 ]] || { echo 'Collector secret file is missing or unsafe.' >&2; exit 1; }
# raw 환경 파일을 실행하지 않고 허용 키·중복·고정 운영 범위 검사
awk '
  /^[[:space:]]*(#|$)/ {next}
  !/^AEGIS_COLLECTOR_[A-Z_]+=/ {exit 1}
  {key=$0; sub(/=.*/, "", key); if (++seen[key]>1) exit 1}
' "$collector" || { echo 'Collector configuration is invalid.' >&2; exit 1; }
get_setting() { awk -v key="$1" 'index($0,key "=")==1 {print substr($0,length(key)+2)}' "$collector"; }
[[ $(get_setting AEGIS_COLLECTOR_ENABLED) = true \
  && $(get_setting AEGIS_COLLECTOR_SOURCE) = SADARI \
  && $(get_setting AEGIS_COLLECTOR_SERVICE) = sadari-api \
  && $(get_setting AEGIS_COLLECTOR_ENVIRONMENT) = prod ]] || { echo 'Collector scope is missing or disabled.' >&2; exit 1; }
endpoint=$(get_setting AEGIS_COLLECTOR_ENDPOINT)
[[ "$endpoint" =~ ^https://[A-Za-z0-9][A-Za-z0-9.-]*(:[0-9]{1,5})?/api/v1/triage/events$ ]] || { echo 'Collector endpoint is invalid.' >&2; exit 1; }
[[ $(get_setting AEGIS_COLLECTOR_WEBHOOK_KEY) =~ ^[a-f0-9]{64}$ \
  && -n $(get_setting AEGIS_COLLECTOR_ALLOWED_ROUTES) ]] || { echo 'Collector key or routes are invalid.' >&2; exit 1; }
for file in .env docker-compose.yml secrets/app.env secrets/firebase-service-account.json secrets/infra.env; do
  [[ -f "$file" && ! -L "$file" ]] || exit 1
done
for file in .env docker-compose.yml app.env firebase-service-account.json; do
  [[ -s "$bundle/$file" && ! -L "$bundle/$file" ]] || exit 1
done
previous=$("$docker_bin" inspect --format '{{.Image}}' sadari-app 2>/dev/null) || exit 1
[[ "$previous" =~ ^sha256:[a-f0-9]{64}$ ]] || exit 1
healthy "$previous" || { echo 'A healthy collector deployment is required for rollback.' >&2; exit 1; }

# 로컬 불변 ID는 pull하지 않고 CI SHA 태그는 설치 전에 받아 불변 ID로 고정
if [[ "$image" != sha256:* ]]; then
  "$docker_bin" pull "$image" >/dev/null 2>&1 || { echo 'Image pull failed; current files were preserved.' >&2; exit 1; }
fi
resolved=$("$docker_bin" image inspect --format '{{.Id}}' "$image" 2>/dev/null) || exit 1
[[ "$resolved" =~ ^sha256:[a-f0-9]{64}$ ]] || exit 1
"$docker_bin" run --rm --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
  --entrypoint sh "$resolved" -c 'grep -aq "org/our/sadari/global/common/logging/AegisCollector.class" /app/sadari.war' \
  >/dev/null 2>&1 || { echo 'Image does not contain the collector.' >&2; exit 1; }
grep -q 'secrets/aegis-collector.env' "$bundle/docker-compose.yml" || { echo 'Collector Compose configuration is missing.' >&2; exit 1; }
APP_IMAGE="$resolved" "$docker_bin" compose --project-name sadari --project-directory "$PWD" --env-file "$bundle/.env" \
  -f "$bundle/docker-compose.yml" config --quiet >/dev/null 2>&1 || { echo 'Compose validation failed.' >&2; exit 1; }

[[ ! -L secrets/deployment-backups ]] || exit 1
install -d -m 700 secrets/deployment-backups
backup=$(mktemp -d "$PWD/secrets/deployment-backups/app.XXXXXX")
cp -p .env docker-compose.yml "$backup/"
cp -p secrets/app.env secrets/firebase-service-account.json "$backup/"
printf '%s\n' "$previous" > "$backup/image-id"
# 초기 수동 배포의 기본 Compose에도 수집 비밀을 인계하는 복구용 override
cat > "$backup/collector.compose.yml" <<EOF
services:
  app:
    image: $previous
    env_file:
      - path: ./secrets/aegis-collector.env
        format: raw
EOF
changed=true
install -m 600 "$bundle/.env" .env
install -m 600 "$bundle/docker-compose.yml" docker-compose.yml
install -m 600 "$bundle/app.env" secrets/app.env
install -m 600 "$bundle/firebase-service-account.json" secrets/firebase-service-account.json
# 재배포에서도 가변 태그가 아닌 검증한 로컬 image ID 유지
printf '\nAPP_IMAGE=%s\n' "$resolved" >> .env
if ! APP_IMAGE="$resolved" compose up -d --no-deps --no-build --pull never app >/dev/null 2>&1; then
  echo 'App startup failed.' >&2
  exit 1
fi
healthy "$resolved" || { echo 'App verification failed.' >&2; exit 1; }
changed=false
echo 'Sadari deployment is healthy; collector settings were preserved.'
