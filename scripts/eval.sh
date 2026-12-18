#!/bin/sh
# Skill 시험을 명령줄로 돌린다 (명세서 5.5). 앱이 떠 있어야 한다. 통과하지 못하면 1 로 끝난다.
# 사용: sh scripts/eval.sh welfare-center [http://localhost:8080]
set -eu
cd "$(dirname "$0")/.."
SKILL=${1:?"Skill 이름이 필요해요 (예: welfare-center)"} API=${2:-http://localhost:8080}/api/admin
val() { grep "^$1=" .env | cut -d= -f2-; }
field() { python3 -c 'import sys,json; print(json.load(sys.stdin).get(sys.argv[1], ""))' "$1"; }
TOKEN=$(printf '{"username":"%s","password":"%s"}' "$(val ADMIN_USERNAME)" "$(val ADMIN_PASSWORD)" |
  curl -sS --fail-with-body "$API/login" -H 'Content-Type: application/json' -d @- | field accessToken)
RES=$(curl -sS -X POST "$API/skills/$SKILL/eval-runs" -H "Authorization: Bearer $TOKEN")
RUN=$(echo "$RES" | field runId)
[ -n "$RUN" ] || { echo "$RES"; exit 1; }
while :; do
  RES=$(curl -sS --fail-with-body "$API/eval-runs/$RUN" -H "Authorization: Bearer $TOKEN")
  STATUS=$(echo "$RES" | field status)
  [ "$STATUS" = running ] || break
  sleep 1
done
echo "$RES" | python3 -m json.tool --no-ensure-ascii
[ "$STATUS" = passed ]
