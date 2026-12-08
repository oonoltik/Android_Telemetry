"""Independent, bounded analytics writes. No raw image, audio, coordinates or face features."""
import datetime as dt
import json
import re
import sqlite3
import time
import uuid
from contextlib import closing

EVENT_TYPES = frozenset('analytics_enabled app_foreground app_background trip_start_requested trip_stop_requested trip_started trip_stopped auto_monitoring_requested trip_archive_opened video_archive_opened glass_game_opened account_opened guide_opened video_play_requested video_mode_requested video_preview_opened video_preview_closed camera_selected camera_switched video_start_requested video_started video_start_failed video_stop_requested video_stopped video_interrupted video_segment_started video_segment_finalized video_error dms_mode dms_window dms_analysis_coverage dms_face_coverage dms_episode_started dms_episode_ended dms_alert dms_ended'.split())
TEXT_FIELDS = {'app_version': 32, 'platform': 16, 'video_session_id': 36, 'trip_session_id': 64, 'camera': 12, 'kind': 64, 'result': 32}
NUM_FIELDS = {'duration_ms': 7 * 86400000, 'count': 1000000000, 'bytes': 10**13}
FIELDS = {'event_id','event_type','occurred_at_ms','app_build'} | TEXT_FIELDS.keys() | NUM_FIELDS.keys()
TOKEN = re.compile(r'^[A-Za-z0-9_.-]+$')
SCHEMA = '''CREATE TABLE IF NOT EXISTS app_events (
 event_id TEXT PRIMARY KEY, device_id TEXT NOT NULL, event_type TEXT NOT NULL,
 occurred_at_ms INTEGER NOT NULL, received_at TEXT NOT NULL,
 app_version TEXT NOT NULL, app_build INTEGER NOT NULL, platform TEXT NOT NULL,
 video_session_id TEXT, trip_session_id TEXT, camera TEXT, kind TEXT, result TEXT,
 duration_ms INTEGER, count INTEGER, bytes INTEGER, payload_json TEXT NOT NULL
)'''


def validate(event):
    if not isinstance(event, dict) or set(event) - FIELDS:
        raise ValueError('unsupported event fields')
    try:
        eid = event['event_id']
        if str(uuid.UUID(eid)) != eid:
            raise ValueError('invalid event id')
        if event['event_type'] not in EVENT_TYPES:
            raise ValueError('unknown event type')
        timestamp = event['occurred_at_ms']
        if type(timestamp) is not int or not 0 < timestamp <= 4102444800000:
            raise ValueError('invalid timestamp')
        if type(event['app_build']) is not int or not 0 < event['app_build'] < 2**31:
            raise ValueError('invalid app build')
        if event['platform'] not in ('android','ios','aosp'):
            raise ValueError('invalid platform')
        if not event['app_version']:
            raise ValueError('missing version')
    except (KeyError, AttributeError, TypeError) as exc:
        raise ValueError('malformed event') from exc
    for k, limit in TEXT_FIELDS.items():
        v = event.get(k)
        if v is not None and (not isinstance(v,str) or not 0 < len(v) <= limit or not TOKEN.fullmatch(v)):
            raise ValueError('invalid ' + k)
    if event.get('camera') not in (None,'road','driver'):
        raise ValueError('invalid camera')
    for k, limit in NUM_FIELDS.items():
        v = event.get(k)
        if v is not None and (type(v) is not int or not 0 <= v <= limit):
            raise ValueError('invalid ' + k)
    # Normalize optional missing fields, so retries with same IDs compare equally.
    return {k:event.get(k) for k in sorted(FIELDS)}


def store_batch(db_path, device_id, events):
    if not isinstance(events,list) or not 1 <= len(events) <= 100:
        raise ValueError('batch must contain 1..100 events')
    clean = [validate(e) for e in events]
    now = dt.datetime.now(dt.timezone.utc).isoformat()
    ids = []
    with closing(sqlite3.connect(db_path, timeout=2)) as c:
        c.execute('PRAGMA busy_timeout=2000')
        with c:
            c.execute(SCHEMA)
            c.execute('CREATE INDEX IF NOT EXISTS app_events_type_time ON app_events(event_type,occurred_at_ms)')
            c.execute('CREATE INDEX IF NOT EXISTS app_events_device_time ON app_events(device_id,occurred_at_ms)')
            c.execute('CREATE INDEX IF NOT EXISTS app_events_video ON app_events(video_session_id,occurred_at_ms)')
            for e in clean:
                payload = json.dumps(e,sort_keys=True,separators=(',',':'))
                prev = c.execute('SELECT device_id,payload_json FROM app_events WHERE event_id=?',(e['event_id'],)).fetchone()
                if prev:
                    if prev != (device_id,payload):
                        raise ValueError('event id conflict')
                else:
                    keys = list(e)
                    c.execute('INSERT INTO app_events ('+','.join(['device_id','received_at','payload_json']+keys)+') VALUES ('+','.join('?' for _ in range(3+len(keys)))+')', [device_id,now,payload]+[e[k] for k in keys])
                ids.append(e['event_id'])
    return {'accepted_event_ids': ids}


def install_routes(app, require_bearer, db_path):
    from fastapi import Request, HTTPException
    from starlette.concurrency import run_in_threadpool

    @app.post('/app/events')
    async def usage_ingest(request: Request):
        device = require_bearer(request)
        # Bounded payload, no unlimited body buffering.
        chunks = bytearray()
        async for part in request.stream():
            chunks.extend(part)
            if len(chunks) > 256000:
                raise HTTPException(413, 'analytics payload too large')
        try:
            data = json.loads(chunks)
            if not isinstance(data,dict) or set(data) != {'events'}:
                raise ValueError('invalid analytics envelope')
            return await run_in_threadpool(store_batch, db_path, device, data['events'])
        except (ValueError,TypeError) as exc:
            raise HTTPException(400, str(exc)) from exc
        except sqlite3.OperationalError as exc:
            raise HTTPException(503, 'analytics storage unavailable') from exc


def summary(db_path, since_ms):
    with closing(sqlite3.connect(db_path,timeout=2)) as c:
        c.row_factory = sqlite3.Row
        c.execute('PRAGMA query_only=ON')
        exists = c.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='app_events'").fetchone()
        if not exists:
            return {'events': [],'video': [],'dms': []}
        grouped = [dict(r) for r in c.execute('SELECT event_type,camera,kind,result,count(*) AS events,count(DISTINCT device_id) AS devices,sum(duration_ms) AS duration_ms,sum(count) AS value_count,sum(bytes) AS bytes FROM app_events WHERE occurred_at_ms>=? GROUP BY event_type,camera,kind,result',(since_ms,))]
        return {'events':grouped}
