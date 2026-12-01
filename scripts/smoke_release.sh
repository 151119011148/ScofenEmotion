#!/usr/bin/env bash
set -Eeuo pipefail
trap 'printf "Smoke check failed at line %s\n" "$LINENO" >&2' ERR

jar=(emotion-server/target/emotion-server-*.jar)
tmp="$(mktemp -d)"
pid=''
cleanup() {
  if [[ -n "$pid" ]]; then
    kill "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
  fi
  if [[ "${1:-0}" != 0 ]]; then
    tail -n 90 "$tmp/server.log" 2>/dev/null || true
  fi
  rm -f "$tmp/server.log"
  rmdir "$tmp"
}
trap 'cleanup $?' EXIT

export MYSQL_PASSWORD=integration-only
export JWT_SECRET=integration-test-jwt-key-with-at-least-32-byte-length
export BOOTSTRAP_ADMIN_USERNAME=smoke_admin
export BOOTSTRAP_ADMIN_PASSWORD=integration-password-2026
export MARKET_DAILY_BAR_ENABLED=false

mysql() {
  docker exec -i -e MYSQL_PWD="$MYSQL_PASSWORD" "$CI_MYSQL_CONTAINER" mysql -uroot "$@"
}

smoke_business() {
  local base=http://127.0.0.1:18080/api token='' result revision strategy run score
  for _ in $(seq 1 12); do
    token="$(curl -fsS -m 5 -H 'Content-Type: application/json' \
      -d '{"username":"smoke_admin","password":"integration-password-2026"}' "$base/auth/login" | jq -r '.data.token // empty')"
    [[ -n "$token" ]] && break
    sleep 1
  done
  [[ -n "$token" ]]
  request() {
    curl -fsS -m 45 -H "Authorization: Bearer $token" -H 'Content-Type: application/json' "$@"
  }

  mysql emotion_dashboard <<'SQL'
INSERT INTO t_stock(code,name,market,board) VALUES ('990001','Sample A',1,'Test');
INSERT INTO t_market_stock(trade_date,code,name,pool,industry,consecutive,change_pct,close_price,amount,seal_amount)
VALUES ('2025-03-04','990001','Sample A','ZT','Test',3,10,10,100000000,30000000);
INSERT INTO t_market_pool_batch (trade_date,closed) VALUES ('2025-03-04',1);
SQL

  echo "Verify ledger revisions and rollback"
  revision="$(request "$base/records/positions/editor?date=2025-03-04" | jq -er '.data.revision')"
  result="$(request -X PUT "$base/records/positions/editor?date=2025-03-04&revision=$revision" \
    -d '[{"stockCode":"990001","quantity":100,"costPrice":9,"status":"持仓中"}]')"
  revision="$(jq -er '.data.revision' <<< "$result")"
  result="$(request "$base/records/positions/exits" -d \
    "{\"sourceDate\":\"2025-03-04\",\"sellDate\":\"2025-03-05\",\"sourceRevision\":\"$revision\",\"sourceRows\":[],\"exits\":[{\"stockCode\":\"990001\",\"sellPrice\":10,\"sellQty\":200}]}")"
  jq -e '.code != 200' <<< "$result" >/dev/null
  result="$(request "$base/records/positions/editor?date=2025-03-04")"
  jq -e --arg revision "$revision" '.data.revision == $revision and (.data.rows | length) == 1' <<< "$result" >/dev/null
  result="$(request "$base/records/positions/exits" -d \
    "{\"sourceDate\":\"2025-03-04\",\"sellDate\":\"2025-03-05\",\"sourceRevision\":\"$revision\",\"exits\":[{\"stockCode\":\"990001\",\"sellPrice\":10,\"sellQty\":100}]}")"
  jq -e '.code == 200' <<< "$result" >/dev/null
  request "$base/records/positions/editor?date=2025-03-05" | jq -e '.data.rows[0].status == "今日清仓"' >/dev/null

  echo "Verify scoring provenance and manual stage"
  request "$base/review/save" -d '{"tradeDate":"2025-03-04","stage":"退潮","stageOverridden":1}' |
    jq -e '.code == 200 and .data.stage == "退潮" and (.data.scoreModelVersion | length) == 64' >/dev/null
  request "$base/records/score-detail?date=2025-03-04" |
    jq -e '.data.preview == false and (.data.modelVersion | length) == 64' >/dev/null
  score="$(request "$base/records/score-history?date=2025-03-04" | jq -er '.data[0].id')"
  request "$base/records/score-history/$score" | jq -e '.data.preview == false' >/dev/null

  echo "Verify atomic candidate publication and history"
  strategy="$(request "$base/waverider/strategies" | jq -er '.data[0].id')"
  result="$(request "$base/waverider/run" -d "{\"strategyId\":$strategy,\"tradeDate\":\"2025-03-04\"}")"
  run="$(jq -er '.data | select(.status=="SUCCESS") | .runId' <<< "$result")"
  mysql emotion_dashboard -e "CREATE TRIGGER fail_candidate BEFORE INSERT ON t_candidate_stock FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='smoke candidate rollback'"
  result="$(request "$base/waverider/run" -d "{\"strategyId\":$strategy,\"tradeDate\":\"2025-03-04\"}")"
  jq -e '.data.status == "FAILED"' <<< "$result" >/dev/null
  mysql emotion_dashboard -e 'DROP TRIGGER fail_candidate'
  request "$base/waverider/candidates?strategyId=$strategy&date=2025-03-04" |
    jq -e --argjson run "$run" '.data.runId == $run and .data.count > 0 and .data.latestAttemptStatus == "FAILED"' >/dev/null
  request "$base/waverider/runs/$run/snapshot" | jq -e '.data.candidates | length > 0' >/dev/null
}

start_and_check() {
  local database="$1" profile="$2" target="$3" task_count="$4" ready=0
  echo "Start profile=$profile database=$database migration-target=$target"
  local url="jdbc:mysql://127.0.0.1:3306/$database?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai"
  SPRING_DATASOURCE_URL="$url" SPRING_FLYWAY_TARGET="$target" java -jar "${jar[0]}" \
    --spring.profiles.active="$profile" --server.port=18080 > "$tmp/server.log" 2>&1 &
  pid=$!
  for _ in $(seq 1 60); do
    kill -0 "$pid" 2>/dev/null || return 1
    if curl -fsS --max-time 2 http://127.0.0.1:18080/actuator/health | grep -q '"status":"UP"'; then
      ready=1
      break
    fi
    sleep 2
  done
  [[ "$ready" = 1 ]]
  if [[ "$target" != 24 ]]; then
    [[ "$(mysql -N "$database" -e 'SELECT COUNT(*) FROM t_flyway_history WHERE version="54" AND success=1')" = 1 ]]
    if [[ "$task_count" = 0 ]]; then
      [[ "$(mysql -N "$database" -e 'SELECT COUNT(*) FROM QRTZ_TRIGGERS')" = 0 ]]
    else
      for _ in $(seq 1 10); do
        [[ "$(mysql -N "$database" -e 'SELECT COUNT(*) FROM QRTZ_TRIGGERS')" -ge "$task_count" ]] && break
        sleep 1
      done
      [[ "$(mysql -N "$database" -e 'SELECT COUNT(*) FROM QRTZ_TRIGGERS')" -ge "$task_count" ]]
    fi
  fi
  if [[ "$database" == emotion_dashboard ]]; then smoke_business; fi
  kill "$pid"
  wait "$pid" || true
  pid=''
}

start_and_check emotion_dashboard local latest 0
mysql -e 'CREATE DATABASE emotion_legacy DEFAULT CHARACTER SET utf8mb4'
BOOTSTRAP_ADMIN_USERNAME= BOOTSTRAP_ADMIN_PASSWORD= start_and_check emotion_legacy local 24 0
mysql emotion_legacy -e 'DROP TABLE t_flyway_history'
start_and_check emotion_legacy prod latest 7
