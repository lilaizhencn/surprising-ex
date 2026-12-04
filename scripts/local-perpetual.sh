#!/usr/bin/env bash
# Persistent local U-margined perpetual environment; never deletes trading data.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOCAL_DIR="${LOCAL_PERPETUAL_DIR:-$HOME/.local/share/surprising-ex/perpetual-pmm-20}"
CONFIG="${LOCAL_PERPETUAL_CONFIG:-$LOCAL_DIR/local.env}"
ACTION="${1:-up}"
fail() { echo "ERROR: $*" >&2; exit 1; }
case "$ACTION" in up|down|status|build) ;; *) fail "usage: $0 {up|down|status|build}" ;; esac
umask 077
mkdir -p "$LOCAL_DIR/logs" "$LOCAL_DIR/pids"
mkdir "$LOCAL_DIR/command.lock" 2>/dev/null || fail "another local-perpetual command is running ($LOCAL_DIR/command.lock)"
trap 'rmdir "$LOCAL_DIR/command.lock"' EXIT
if [[ ! -f "$CONFIG" ]]; then
  [[ "$ACTION" == up || "$ACTION" == build ]] || fail "configuration missing: $CONFIG"
  cat > "$CONFIG" <<CONFIG
# Local test environment only. Shell syntax; loaded once for the whole stack.
# Set MANAGE_POSTGRES=false to use an existing database with the credentials below.
MANAGE_POSTGRES=true
POSTGRES_HOST=127.0.0.1
POSTGRES_PORT=15432
POSTGRES_DB=surprising_exchange
POSTGRES_USER=surprising
POSTGRES_PASSWORD=$(openssl rand -hex 24)
# Set MANAGE_REDIS / MANAGE_KAFKA=false to use existing local dependencies.
MANAGE_REDIS=true
VALKEY_HOST=127.0.0.1
VALKEY_PORT=16379
MANAGE_KAFKA=true
KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:19092
GATEWAY_JWT_SECRET=$(openssl rand -hex 48)
FRONTEND_PORT=5174
# false skips the dedicated AnyTLS client and leaves price feeds on a direct connection.
ANYTLS_ENABLED=true
CONFIG
  echo "Created configuration: $CONFIG"
fi
set -a
source "$CONFIG"
set +a
export FRONTEND_PORT="${FRONTEND_PORT:-5174}"
export FRONTEND_DIR="${FRONTEND_DIR:-$ROOT/../surprising-ex-web}"
export JAVA_HOME="${JAVA_HOME:-$(java -XshowSettings:properties -version 2>&1 | awk -F'= ' '/^    java.home = /{print $2; exit}')}"
export PATH="$JAVA_HOME/bin:$PATH"
# Homebrew keeps PostgreSQL keg-only. Other installations can supply PATH.
if ! command -v pg_ctl >/dev/null && command -v brew >/dev/null; then
  export PATH="$(brew --prefix postgresql@18)/bin:$PATH"
fi
export ARTIFACT_ROOT="$LOCAL_DIR/artifacts"
export RUNTIME_ROOT="$LOCAL_DIR/runtime" RUN_ID=local-perpetual POSTGRES_MODE=native
export CORE_AERON_BASE_DIR="$LOCAL_DIR/core-driver" APP_AERON_DIR="$LOCAL_DIR/app-driver"
[[ ! -f "$LOCAL_DIR/market-ids.env" ]] || source "$LOCAL_DIR/market-ids.env"
export SPRING_PROFILES_ACTIVE="${SPRING_PROFILES_ACTIVE:-local}"
export PRICE_CONSUMER_REQUIRED_INSTRUMENT_IDS PRICE_INDEX_REQUIRED_INSTRUMENT_IDS READINESS_INSTRUMENT_ID
FRONTEND_DIR="${FRONTEND_DIR:-$ROOT/../surprising-ex-web}"
backend() { "$ROOT/scripts/linear-perpetual-single-node.sh" "$@"; }
spot_core() {
  ACTION="$1" CORE_ONLY=true PRODUCT_LINE=SPOT RUN_ID=local-spot \
    REALTIME_PUBLISH_CHANNEL="aeron:udp?endpoint=127.0.0.1:21010" \
    REALTIME_CORE_CONTROL_CHANNEL="aeron:udp?endpoint=127.0.0.1:20020" \
    AERON_CLUSTER_HOSTNAMES=127.0.0.1 AERON_HOSTNAMES=127.0.0.1 AERON_EGRESS_HOSTNAME=127.0.0.1 \
    SURPRISING_AERON_ACCOUNT_LANES=1 SURPRISING_AERON_MATCHING_ENGINES=1 \
    POSTGRES_MODE=native JFR_ENABLED="${JFR_ENABLED:-false}" JFR_SETTINGS="${JFR_SETTINGS:-default}" \
    JVM_XMS="${JVM_XMS:-256m}" JVM_XMX="${JVM_XMX:-1g}" JVM_CORE_XMX="${JVM_CORE_XMX:-512m}" \
    JVM_GC="${JVM_GC:-G1}" JVM_ALWAYS_PRETOUCH="${JVM_ALWAYS_PRETOUCH:-false}" \
    AERON_THREADING_MODE="${AERON_THREADING_MODE:-SHARED}" \
    "$ROOT/scripts/start-product-line-providers.sh"
}
label() { printf 'com.surprising.local-perpetual.%s' "$1"; }
alive() {
  local name="$1" pid
  [[ -f "$LOCAL_DIR/pids/$name.pid" ]] || return 1
  pid="$(cat "$LOCAL_DIR/pids/$name.pid")"
  [[ "$pid" =~ ^[0-9]+$ ]] || return 1
  # launchd owns the current child; PID files are refreshed after KeepAlive restarts.
  if [[ "$(uname)" == Darwin ]]; then
    local details
    details="$(launchctl print "gui/$(id -u)/$(label "$name")" 2>/dev/null)" || return 1
    grep -Fq "$LOCAL_DIR" <<< "$details" || return 1
    pid="$(awk '/pid =/{print $3; exit}' <<< "$details")"
    [[ "$pid" =~ ^[0-9]+$ ]] && kill -0 "$pid" 2>/dev/null || return 1
    printf '%s\n' "$pid" > "$LOCAL_DIR/pids/$name.pid"
  else
    kill -0 "$pid" 2>/dev/null || return 1
    ps -p "$pid" -o command= | grep -F -- "$LOCAL_DIR" >/dev/null ||
      [[ "$(readlink "/proc/$pid/cwd")" == "$LOCAL_DIR/redis" ]]
  fi
}
start() {
  local name="$1" pid
  shift
  if alive "$name"; then return; fi
  if [[ "$(uname)" == Darwin ]]; then
    launchctl remove "$(label "$name")" >/dev/null 2>&1 || true
    launchctl submit -l "$(label "$name")" -o "$LOCAL_DIR/logs/$name.log" -e "$LOCAL_DIR/logs/$name.log" -- "$@"
    for ((i=0;i<10;i++)); do
      pid="$(launchctl print "gui/$(id -u)/$(label "$name")" 2>/dev/null | awk '/pid =/{print $3; exit}')" || true
      if [[ "$pid" =~ ^[0-9]+$ ]]; then break; fi
      sleep 1
    done
  else
    command -v setsid >/dev/null || fail 'setsid is required'
    nohup setsid "$@" > "$LOCAL_DIR/logs/$name.log" 2>&1 < /dev/null &
    pid=$!
  fi
  [[ "${pid:-}" =~ ^[0-9]+$ ]] || fail "could not start $name; see $LOCAL_DIR/logs/$name.log"
  echo "$pid" > "$LOCAL_DIR/pids/$name.pid"
}
stop() {
  local name="$1"
  if [[ "$(uname)" == Darwin ]]; then
    local details
    details="$(launchctl print "gui/$(id -u)/$(label "$name")" 2>/dev/null)" || details=''
    if [[ -n "$details" ]]; then
      grep -Fq "$LOCAL_DIR" <<< "$details" || fail "refusing to stop $name owned by another runtime"
      launchctl remove "$(label "$name")" >/dev/null 2>&1 || true
    fi
  elif alive "$name"; then
    kill -TERM "$(cat "$LOCAL_DIR/pids/$name.pid")"
  fi
  rm -f "$LOCAL_DIR/pids/$name.pid"
}
# Dedicated local price proxy. Credentials stay in the checkout; launchd starts the
# staged copy because it cannot reliably read a program under Desktop privacy protection.
ANYTLS_DIR="$ROOT/anytls"
ANYTLS_PORT=27990
ANYTLS_SERVER=43.110.44.53
ANYTLS_SERVER_PORT=24443
ANYTLS_SNI=aliyun-wallet
ANYTLS_SSH_HOST=aliyun-wallet
retire_anytls_login_item() {
  launchctl bootout "gui/$(id -u)/com.surprising.anytls-client" >/dev/null 2>&1 ||
    launchctl remove com.surprising.anytls-client >/dev/null 2>&1 || true
  rm -f "$HOME/Library/LaunchAgents/com.surprising.anytls-client.plist"
}
stop_managed_anytls() {
  retire_anytls_login_item
  stop anytls
}
refresh_anytls() {
  local staged="$LOCAL_DIR/anytls"
  command -v scp >/dev/null || fail 'missing executable: scp'
  [[ -x "$ANYTLS_DIR/sing-box" ]] || fail "missing AnyTLS client: $ANYTLS_DIR/sing-box"
  stop_managed_anytls
  for ((i=0;i<10;i++)); do
    nc -z 127.0.0.1 "$ANYTLS_PORT" >/dev/null 2>&1 || break
    sleep 1
  done
  nc -z 127.0.0.1 "$ANYTLS_PORT" >/dev/null 2>&1 && fail "port $ANYTLS_PORT is occupied by another process"
  mkdir -p "$ANYTLS_DIR" "$staged"
  chmod 700 "$ANYTLS_DIR" "$staged"
  scp -q -o BatchMode=yes -o ConnectTimeout=20 \
    "$ANYTLS_SSH_HOST:/etc/sing-box/cert.pem" "$ANYTLS_DIR/cert.pem.tmp"
  scp -q -o BatchMode=yes -o ConnectTimeout=20 \
    "$ANYTLS_SSH_HOST:/etc/sing-box/password" "$ANYTLS_DIR/password.tmp"
  mv "$ANYTLS_DIR/cert.pem.tmp" "$ANYTLS_DIR/cert.pem"
  mv "$ANYTLS_DIR/password.tmp" "$ANYTLS_DIR/password"
  chmod 600 "$ANYTLS_DIR/cert.pem" "$ANYTLS_DIR/password"
  grep -q -- '-----BEGIN CERTIFICATE-----' "$ANYTLS_DIR/cert.pem" ||
    fail 'fetched proxy certificate is not a PEM certificate'
  cp -p "$ANYTLS_DIR/sing-box" "$staged/sing-box"
  cp -p "$ANYTLS_DIR/cert.pem" "$staged/cert.pem"
  chmod 755 "$staged/sing-box"
  chmod 600 "$staged/cert.pem"
  python3 - "$ANYTLS_DIR" "$staged" "$ANYTLS_SERVER" "$ANYTLS_SERVER_PORT" "$ANYTLS_SNI" "$ANYTLS_PORT" <<'PY'
import json, pathlib, sys
source, runtime, server, server_port, sni, listen_port = sys.argv[1:]
password = pathlib.Path(source, "password").read_text().strip("\r\n")
if not password:
    raise SystemExit("fetched proxy password is empty")
def write(directory, certificate):
    config = {
        "log": {"level": "info", "timestamp": True},
        "inbounds": [{
            "type": "mixed", "tag": "local-in", "listen": "127.0.0.1",
            "listen_port": int(listen_port),
        }],
        "outbounds": [{
            "type": "anytls", "tag": "proxy",
            "server": server, "server_port": int(server_port), "password": password,
            "tls": {"enabled": True, "server_name": sni, "certificate_path": certificate},
        }],
        "route": {"final": "proxy"},
    }
    path = pathlib.Path(directory, "client.json")
    path.write_text(json.dumps(config, indent=2) + "\n")
    path.chmod(0o600)
write(source, str(pathlib.Path(source, "cert.pem")))
write(runtime, str(pathlib.Path(runtime, "cert.pem")))
PY
  if ! "$staged/sing-box" check -c "$staged/client.json" >"$LOCAL_DIR/logs/anytls-check.log" 2>&1; then
    fail "proxy client config rejected; see $LOCAL_DIR/logs/anytls-check.log"
  fi
  start anytls "$staged/sing-box" run -c "$staged/client.json"
  for ((i=0;i<20;i++)); do
    nc -z 127.0.0.1 "$ANYTLS_PORT" >/dev/null 2>&1 && return
    alive anytls || fail "proxy exited; see $LOCAL_DIR/logs/anytls.log"
    sleep 1
  done
  fail "proxy did not listen on 127.0.0.1:$ANYTLS_PORT; see $LOCAL_DIR/logs/anytls.log"
}
wait_port() {
  local host="$1" port="$2"
  for ((i=0;i<90;i++)); do
    if nc -z "$host" "$port" >/dev/null 2>&1; then return; fi
    sleep 1
  done
  fail "dependency unavailable $host:$port; see $LOCAL_DIR/logs"
}
free_port() { ! nc -z 127.0.0.1 "$1" >/dev/null 2>&1 || fail "port $1 already occupied by another process"; }
build() {
  java -version
  java -version 2>&1 | grep -Eq 'version "27([."]|$)' || fail 'HotSpot JDK 27 is required'
  java -version 2>&1 | grep -Eq 'OpenJDK.*Server VM|HotSpot' || fail 'HotSpot JDK 27 is required'
  mvn -version
  if [[ "${SKIP_BUILD:-false}" != true ]]; then
    mvn -f "$ROOT/pom.xml" -pl surprising-aeron-core/surprising-aeron-service,surprising-aeron-core/surprising-aeron-tools,surprising-gateway,surprising-maker -am package -DskipTests
  fi
}
case "$ACTION" in
  build) build; exit ;;
  status)
    backend status
    check_ports=(9094)
    [[ "${MAKER_ENABLED:-true}" == true ]] && check_ports+=(9096)
    for port in "${check_ports[@]}"; do
      health_path="/actuator/health"
      [[ "$port" == 9094 ]] && health_path="/actuator/health/liveness"
      curl --fail --silent --max-time 5 "http://127.0.0.1:$port$health_path" >/dev/null || fail "unhealthy service on port $port"
    done
    # HTTP health alone does not prove the restarted Core has finished replay.
    if [[ -n "${READINESS_INSTRUMENT_ID:-}" ]]; then
    curl --fail --silent --max-time 5 -H 'X-Product-Line: LINEAR_PERPETUAL' \
      "http://127.0.0.1:9094/api/v1/trading/market/orderbook?instrumentId=$READINESS_INSTRUMENT_ID&depth=1" \
      >/dev/null || fail 'Core query unavailable: process may still be recovering; inspect core-node0.log'
    fi
    for name in postgres redis kafka frontend checkpoints anytls; do
      if alive "$name"; then echo "$name=RUNNING"; else echo "$name=STOPPED_OR_EXTERNAL"; fi
    done
    echo "PAGE=http://127.0.0.1:$FRONTEND_PORT/trade/usd-perpetual"
    exit ;;
  down)
    stop checkpoints
    stop frontend
    spot_core down || true
    backend down
    stop kafka
    stop redis
    if [[ "${MANAGE_POSTGRES:-false}" == true && -f "$LOCAL_DIR/postgres/PG_VERSION" ]]; then
      pg_ctl -D "$LOCAL_DIR/postgres" -m fast -w stop || true
    fi
    stop postgres
    stop awake
    stop_managed_anytls
    echo "Stopped. Data retained: $LOCAL_DIR"
    exit ;;
esac
java -version 2>&1 | grep -Eq 'version "27([."]|$)' || fail 'HotSpot JDK 27 is required'
java -version 2>&1 | grep -Eq 'OpenJDK.*Server VM|HotSpot' || fail 'HotSpot JDK 27 is required'
[[ $(df -Pk "$LOCAL_DIR" | awk 'END {print $4}') -gt 5242880 ]] || fail 'less than 5 GiB disk space'
for bin in curl nc psql node rsync python3; do command -v "$bin" >/dev/null || fail "missing executable: $bin"; done
if [[ "${MANAGE_POSTGRES:-false}" == true ]]; then
  for bin in initdb postgres pg_ctl createdb; do command -v "$bin" >/dev/null || fail "install PostgreSQL 18: missing $bin"; done
fi
if [[ "${MANAGE_REDIS:-false}" == true ]]; then command -v redis-server >/dev/null || fail 'install Redis: missing redis-server'; fi
if [[ "${MANAGE_KAFKA:-false}" == true ]]; then
  for bin in kafka-storage kafka-server-start; do command -v "$bin" >/dev/null || fail "install Kafka 4.3: missing $bin"; done
fi
[[ -f "$FRONTEND_DIR/node_modules/vite/bin/vite.js" ]] || fail "run npm ci in $FRONTEND_DIR first"
if [[ "${ANYTLS_ENABLED:-true}" == true ]]; then
  export PRICE_HTTP_PROXY_ENABLED=true
  export PRICE_HTTP_PROXY_HOST=127.0.0.1
  export PRICE_HTTP_PROXY_PORT="$ANYTLS_PORT"
  refresh_anytls
else
  stop_managed_anytls
fi
# A successful repeated up is a no-op; a partially running backend must be stopped explicitly.
if backend status > "$LOCAL_DIR/logs/status.log" 2>&1; then
  echo 'Backend already running.'
  [[ "${ANYTLS_ENABLED:-true}" == true ]] &&
    echo 'Proxy refreshed. Run down then up before an already running Gateway uses it.'
else
  for pidfile in "$RUNTIME_ROOT/$RUN_ID/pids/"*.pid; do
    [[ -f "$pidfile" ]] || continue
    if kill -0 "$(cat "$pidfile")" 2>/dev/null; then fail "partial backend detected; run $0 down before up"; fi
  done
  if [[ "${MANAGE_POSTGRES:-false}" == true ]] && ! alive postgres; then
    [[ "$POSTGRES_HOST" == 127.0.0.1 ]] || fail 'managed PostgreSQL must bind localhost'
    free_port "$POSTGRES_PORT"
    if [[ ! -f "$LOCAL_DIR/postgres/PG_VERSION" ]]; then
      printf '%s\n' "$POSTGRES_PASSWORD" > "$LOCAL_DIR/pg-password"
      initdb -D "$LOCAL_DIR/postgres" -U "$POSTGRES_USER" --pwfile="$LOCAL_DIR/pg-password" --auth-host=scram-sha-256 --auth-local=trust > "$LOCAL_DIR/logs/initdb.log"
      rm "$LOCAL_DIR/pg-password"
    fi
    start postgres /usr/bin/env LC_ALL=C "$(command -v postgres)" -D "$LOCAL_DIR/postgres" -h 127.0.0.1 -p "$POSTGRES_PORT"
    wait_port "$POSTGRES_HOST" "$POSTGRES_PORT"
    if ! PGPASSWORD="$POSTGRES_PASSWORD" psql -h "$POSTGRES_HOST" -p "$POSTGRES_PORT" -U "$POSTGRES_USER" -d postgres -Atc 'SELECT datname FROM pg_database' | grep -Fxq "$POSTGRES_DB"; then
      PGPASSWORD="$POSTGRES_PASSWORD" createdb -h "$POSTGRES_HOST" -p "$POSTGRES_PORT" -U "$POSTGRES_USER" "$POSTGRES_DB"
    fi
  fi
  if [[ "${MANAGE_POSTGRES:-false}" == true ]]; then
    schema_present="$(PGPASSWORD="$POSTGRES_PASSWORD" psql -h "$POSTGRES_HOST" -p "$POSTGRES_PORT" -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Atqc "SELECT to_regclass('public.instruments') IS NOT NULL")"
    if [[ ! -f "$LOCAL_DIR/catalog-ready" ]]; then
      [[ ! -d "$RUNTIME_ROOT/$RUN_ID/aeron" ]] || fail 'existing Core data without catalog marker; refusing to alter instrument units'
      if [[ "$schema_present" != t ]]; then
      PGPASSWORD="$POSTGRES_PASSWORD" psql -v ON_ERROR_STOP=1 -h "$POSTGRES_HOST" -p "$POSTGRES_PORT" -U "$POSTGRES_USER" -d "$POSTGRES_DB" -f "$ROOT/init.sql" > "$LOCAL_DIR/logs/schema.log" 2>&1
      fi
      PGPASSWORD="$POSTGRES_PASSWORD" psql -v ON_ERROR_STOP=1 -h "$POSTGRES_HOST" -p "$POSTGRES_PORT" -U "$POSTGRES_USER" -d "$POSTGRES_DB" -f "$ROOT/deployment/local-perpetual/catalog.sql" >> "$LOCAL_DIR/logs/schema.log" 2>&1
      PGPASSWORD="$POSTGRES_PASSWORD" psql -v ON_ERROR_STOP=1 -h "$POSTGRES_HOST" -p "$POSTGRES_PORT" -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "UPDATE instruments SET min_valid_index_sources = 1;" >> "$LOCAL_DIR/logs/schema.log" 2>&1
      touch "$LOCAL_DIR/catalog-ready"
    fi
  fi
  cp "$ROOT/deployment/local-perpetual/logback.xml" "$LOCAL_DIR/logback.xml"
  export LOGGING_CONFIG="file:$LOCAL_DIR/logback.xml"
  python3 "$ROOT/scripts/render-local-market-ids.py" "$LOCAL_DIR"
  source "$LOCAL_DIR/market-ids.env"
  export PRICE_CONSUMER_REQUIRED_INSTRUMENT_IDS PRICE_INDEX_REQUIRED_INSTRUMENT_IDS READINESS_INSTRUMENT_ID
  if [[ "${MANAGE_REDIS:-false}" == true ]] && ! alive redis; then
    [[ "$VALKEY_HOST" == 127.0.0.1 ]] || fail 'managed Redis must bind localhost'
    free_port "$VALKEY_PORT"
    mkdir -p "$LOCAL_DIR/redis"
    start redis "$(command -v redis-server)" --bind 127.0.0.1 --port "$VALKEY_PORT" --dir "$LOCAL_DIR/redis" --appendonly no --save "" --logfile "$LOCAL_DIR/logs/redis-server.log"
  fi
  if [[ "${MANAGE_KAFKA:-false}" == true ]] && ! alive kafka; then
    [[ "$KAFKA_BOOTSTRAP_SERVERS" == 127.0.0.1:19092 ]] || fail 'managed Kafka uses 127.0.0.1:19092; disable management for external Kafka'
    free_port 19092
    free_port 19093
    cat > "$LOCAL_DIR/kafka.properties" <<KAFKA
process.roles=broker,controller
node.id=1
controller.quorum.bootstrap.servers=127.0.0.1:19093
listeners=PLAINTEXT://127.0.0.1:19092,CONTROLLER://127.0.0.1:19093
advertised.listeners=PLAINTEXT://127.0.0.1:19092
controller.listener.names=CONTROLLER
listener.security.protocol.map=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT
inter.broker.listener.name=PLAINTEXT
log.dirs=$LOCAL_DIR/kafka
num.partitions=1
offsets.topic.num.partitions=1
transaction.state.log.num.partitions=1
offsets.topic.replication.factor=1
transaction.state.log.replication.factor=1
transaction.state.log.min.isr=1
log.retention.hours=24
log.segment.bytes=67108864
log.retention.bytes=134217728
KAFKA
    rm -rf "$LOCAL_DIR/kafka"
    kafka-storage format --standalone -t "$(kafka-storage random-uuid)" -c "$LOCAL_DIR/kafka.properties" > "$LOCAL_DIR/logs/kafka-format.log" 2>&1
    start kafka /usr/bin/env JAVA_HOME="$JAVA_HOME" KAFKA_HEAP_OPTS='-Xms256m -Xmx512m' LOG_DIR="$LOCAL_DIR/logs" "$(command -v kafka-server-start)" "$LOCAL_DIR/kafka.properties"
  fi
  wait_port "$POSTGRES_HOST" "$POSTGRES_PORT"
  wait_port "$VALKEY_HOST" "$VALKEY_PORT"
  wait_port "${KAFKA_BOOTSTRAP_SERVERS%:*}" "${KAFKA_BOOTSTRAP_SERVERS##*:}"
  # Rebuild incrementally before staging; an existing JAR does not prove it matches this checkout.
  build
  if [[ "$(uname)" == Darwin ]]; then start awake /bin/bash -c '/usr/bin/caffeinate -is & wait' "$LOCAL_DIR"; fi
  # launchd cannot reliably read a checkout under macOS Desktop privacy protection.
  # Stage exactly the built artifacts, keeping the same module-relative paths.
  export ARTIFACT_ROOT="$LOCAL_DIR/artifacts"
  while IFS= read -r jar; do
    relative="${jar#"$ROOT/"}"
    mkdir -p "$ARTIFACT_ROOT/$(dirname "$relative")"
    cp "$jar" "$ARTIFACT_ROOT/$relative"
  done < <(find "$ROOT" -path '*/target/*.jar' -not -path '*/target/*/*' -type f)
  # Clean stale Aeron / driver / checkpoint / Valkey read-view state on startup so local runs start from a clean cluster.
  rm -rf "$LOCAL_DIR/runtime/$RUN_ID/aeron" "$LOCAL_DIR/runtime/local-spot/aeron" \
         "$LOCAL_DIR/core-driver"* "$LOCAL_DIR/app-driver"* \
         "$LOCAL_DIR/runtime/$RUN_ID/trade-export" "$LOCAL_DIR/runtime/local-spot/trade-export" \
         "$LOCAL_DIR/runtime/$RUN_ID/data/kafka-streams" "$LOCAL_DIR/runtime/$RUN_ID/candlestick-state" \
         "$LOCAL_DIR/runtime/local-spot/data/kafka-streams" "$LOCAL_DIR/runtime/local-spot/candlestick-state" \
         "$LOCAL_DIR/runtime/$RUN_ID/trade-export-checkpoint"*
  redis-cli -h "$VALKEY_HOST" -p "$VALKEY_PORT" FLUSHALL >/dev/null 2>&1 || true
  PGPASSWORD="$POSTGRES_PASSWORD" psql -v ON_ERROR_STOP=1 -h "$POSTGRES_HOST" -p "$POSTGRES_PORT" -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "
    DO \$\$ DECLARE r record;
    BEGIN
      FOR r IN SELECT tablename FROM pg_tables WHERE schemaname = 'public' AND tablename LIKE 'core_%' LOOP
        EXECUTE 'TRUNCATE TABLE ' || quote_ident(r.tablename) || ' CASCADE';
      END LOOP;
    END \$\$;
  " >/dev/null
  spot_core up
  backend up
fi
# Business settings and account funding are managed in the admin Web.
# Completed snapshots bound recovery work after an unattended service restart.
mkdir -p "$LOCAL_DIR/bin"
cp "$ROOT/scripts/checkpoint-local-perpetual.py" "$LOCAL_DIR/bin/checkpoint-local-perpetual.py"
start checkpoints "$(command -v python3)" "$LOCAL_DIR/bin/checkpoint-local-perpetual.py" \
  --runtime "$LOCAL_DIR" --java "$JAVA_HOME/bin/java" \
  --tools-jar "$ARTIFACT_ROOT/surprising-aeron-core/surprising-aeron-tools/target/surprising-aeron-tools.jar"
if ! alive frontend; then
  free_port "$FRONTEND_PORT"
  mkdir -p "$LOCAL_DIR/web"
  rsync -a --delete --exclude .git --exclude .codegraph --exclude .wrangler --exclude /dist "$FRONTEND_DIR/" "$LOCAL_DIR/web/"
  # Live feeds must not pay React development instrumentation costs in the demo.
  (cd "$LOCAL_DIR/web" && VITE_API_BASE_URL="http://127.0.0.1:9094" VITE_WS_BASE_URL="ws://127.0.0.1:8081/ws/v1" npm run build) > "$LOCAL_DIR/logs/frontend-build.log" 2>&1
  start frontend /bin/bash -c 'cd "$1"; exec "$2" "$1/node_modules/vite/bin/vite.js" preview --host 127.0.0.1 --port "$3" --strictPort' "$LOCAL_DIR" "$LOCAL_DIR/web" "$(command -v node)" "$FRONTEND_PORT"
fi
wait_port 127.0.0.1 "$FRONTEND_PORT"
echo 'SERVICES=ready; configure and enable maker strategies in the admin Web'
[[ "${ANYTLS_ENABLED:-true}" == true ]] && echo "PROXY=http://127.0.0.1:$ANYTLS_PORT"
echo "PAGE=http://127.0.0.1:$FRONTEND_PORT/trade/usd-perpetual"
echo "CONFIG=$CONFIG"
echo "LOGS=$RUNTIME_ROOT/$RUN_ID/logs"
