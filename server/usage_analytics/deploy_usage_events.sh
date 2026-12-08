#!/usr/bin/env bash
# Run only in an authorized root shell on the intended telemetry server.
set -euo pipefail
BASE=/opt/telemetry
CONTAINER=telemetry-backend
SRC="${1:?Usage: bash deploy_usage_events.sh /path/to/usage_events.py}"
SRC=$(realpath "$SRC")
cd "$BASE"
F=dashcam/usage_events.py
MARK='install_usage_routes(app, require_bearer, DB_PATH, require_admin)'
test -f "$SRC" && test -f server.py && test -d dashcam
# Refuse to alter a different or unhealthy service layout.
test "$(docker inspect -f '{{.State.Running}}' "$CONTAINER")" = true
docker inspect -f '{{range .Mounts}}{{println .Source .Destination}}{{end}}' "$CONTAINER" | grep -Fx "$BASE/dashcam /app/dashcam" >/dev/null
docker inspect -f '{{range .Mounts}}{{println .Source .Destination}}{{end}}' "$CONTAINER" | grep -Fx "$BASE/server.py /app/server.py" >/dev/null
curl -fsS --max-time 5 http://127.0.0.1:8000/health >/dev/null
python3 - "$SRC" <<'PY'
import ast,sys,pathlib
s=pathlib.Path('server.py').read_text(); t=ast.parse(s)
f={n.name:n for n in t.body if isinstance(n,(ast.FunctionDef,ast.AsyncFunctionDef))}
assert 'require_bearer' in f and 'require_admin' in f and 'DB_PATH' in s
assert isinstance(f['require_bearer'],ast.FunctionDef), 'Unsupported async bearer helper'
assert len(f['require_bearer'].args.args)==1
assert len(f['require_admin'].args.args)==2
m=pathlib.Path(sys.argv[1]).read_text();compile(m,'usage_events.py','exec');assert 'video_preview_requested' in m
if '/app/events' in s and 'install_usage_routes' not in s: raise SystemExit('Existing incompatible route; abort')
PY
# Execute the release module with isolated authentication and SQLite inside the real container.
{ cat "$SRC"; cat <<'PY'

if __name__ == '__main__':
    import tempfile
    from fastapi import FastAPI, HTTPException
    from fastapi.testclient import TestClient
    from pathlib import Path
    def auth(req):
        if req.headers.get('authorization') != 'Bearer isolated-test': raise HTTPException(401,'unauthorized')
        return 'isolated-test-device'
    def admin(key,req):
        if key != 'isolated-admin': raise HTTPException(401,'unauthorized')
    with tempfile.TemporaryDirectory() as d:
        a=FastAPI(); install_routes(a,auth,str(Path(d)/'test.sqlite'),admin); t=TestClient(a)
        rows=[dict(event_id=str(uuid.uuid4()),event_type='video_preview_requested',occurred_at_ms=1796720000000,app_version='1.12',app_build=12,platform='android',camera='road',result=x) for x in ('show','hide','show','hide')]
        body={'events':rows};h={'Authorization':'Bearer isolated-test'}
        assert t.post('/app/events',json=body).status_code==401
        for _ in range(2): assert t.post('/app/events',json=body,headers=h).json()['accepted_event_ids']==[r['event_id'] for r in rows]
        assert t.get('/admin/app-events/summary').status_code==401
        r=t.get('/admin/app-events/summary',headers={'X-Admin-Key':'isolated-admin'});assert r.status_code==200,r.text;assert r.json()['totals']['events']==4
        print('ISOLATED_HTTP_TEST_OK')
PY
} | docker exec -i "$CONTAINER" python3 -
B="$BASE/backups/usage-analytics-$(date -u +%Y%m%dT%H%M%SZ)-$$"
mkdir -p "$B"; cp -a server.py "$B/server.py"
if [ -e "$F" ]; then cp -a "$F" "$B/usage_events.py"; fi
H=$(sha256sum server.py | cut -d' ' -f1)
python3 - "$B" <<'PY'
import pathlib,sys
p=pathlib.Path(sys.argv[1]);s=(p/'server.py').read_text()
mark='install_usage_routes(app, require_bearer, DB_PATH, require_admin)'
if mark not in s:
    assert 'install_usage_routes' not in s,'Unexpected route setup'
    s+='\n# DriveTelemetry 1.12: additive authenticated product analytics.\nfrom dashcam.usage_events import install_routes as install_usage_routes\n'+mark+'\n'
assert s.count(mark)==1
compile(s,'server.py','exec');(p/'server.py.new').write_text(s)
PY
test "$H" = "$(sha256sum server.py | cut -d' ' -f1)"
rollback() {
    trap - ERR
    cat "$B/server.py" > server.py
    if [ -f "$B/usage_events.py" ]; then cp -a "$B/usage_events.py" "$F"; else rm -f "$F"; fi
    docker restart "$CONTAINER" >/dev/null
    echo "ROLLBACK: $B" >&2
}
trap 'rollback; exit 1' ERR
install -m 0644 "$SRC" "$F"
docker exec "$CONTAINER" python3 -c 'from dashcam.usage_events import EVENT_TYPES; assert "video_preview_requested" in EVENT_TYPES'
cat "$B/server.py.new" > server.py
docker restart "$CONTAINER" >/dev/null
C=000
for i in $(seq 1 20); do C=$(curl -s -m 2 -o /dev/null -w '%{http_code}' http://127.0.0.1:8000/health || true); [ "$C" = 200 ] && break; sleep 1; done
if [ "$C" != 200 ]; then rollback; exit 1; fi
P=$(curl -s -m 5 -X POST -H 'Content-Type: application/json' --data '{"events":[]}' -o /dev/null -w '%{http_code}' http://127.0.0.1:8000/app/events)
A=$(curl -s -m 5 -o /dev/null -w '%{http_code}' http://127.0.0.1:8000/admin/app-events/summary)
if [ "$P" != 401 ] || [ "$A" != 401 ]; then rollback; exit 1; fi
trap - ERR
printf 'DEPLOY_OK health=%s unauth_ingest=%s unauth_admin=%s backup=%s\n' "$C" "$P" "$A" "$B"
