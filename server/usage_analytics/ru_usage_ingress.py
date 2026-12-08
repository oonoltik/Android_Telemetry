"""RU ingress for app analytics. EU is the sole authoritative event store."""
import asyncio
import hashlib
import json
import logging
import os
import sqlite3
import time
from contextlib import closing, suppress
from pathlib import Path

import httpx
from fastapi import HTTPException, Request
from fastapi.responses import JSONResponse, Response
from starlette.concurrency import run_in_threadpool

from usage_events import validate

MAX_BODY = 256000
MAX_ROWS = 10000
MAX_BYTES = 64 * 1024 * 1024
RETRYABLE = {408, 425, 429, 404}
LOG = logging.getLogger("uvicorn.error")


class Outbox:
    def __init__(self, path):
        self.path = str(path)

    def connect(self):
        c = sqlite3.connect(self.path, timeout=2)
        c.row_factory = sqlite3.Row
        return c

    def initialize(self):
        fd = os.open(self.path, os.O_CREAT | os.O_RDWR, 0o600)
        os.close(fd)
        os.chmod(self.path, 0o600)
        with closing(self.connect()) as c, c:
            c.execute("""CREATE TABLE IF NOT EXISTS usage_outbox(
                id TEXT PRIMARY KEY, payload BLOB NOT NULL, auth TEXT NOT NULL,
                created REAL NOT NULL, next_attempt REAL NOT NULL,
                attempts INTEGER NOT NULL DEFAULT 0, rejected INTEGER,
                last_status INTEGER)""")
            c.execute("CREATE INDEX IF NOT EXISTS usage_outbox_due ON usage_outbox(rejected,next_attempt)")

    @staticmethod
    def key(body, auth):
        return hashlib.sha256(auth.encode("utf8") + b"\0" + body).hexdigest()

    def put(self, body, auth):
        key = self.key(body, auth)
        now = time.time()
        with closing(self.connect()) as c, c:
            c.execute("BEGIN IMMEDIATE")
            c.execute("DELETE FROM usage_outbox WHERE rejected IS NOT NULL AND created < ?", (now - 7*86400,))
            row = c.execute("SELECT rejected FROM usage_outbox WHERE id=?", (key,)).fetchone()
            if row is not None:
                return row["rejected"] is None
            n, size = c.execute("SELECT count(*),coalesce(sum(length(payload)+length(auth)),0) FROM usage_outbox").fetchone()
            if n >= MAX_ROWS or size + len(body) + len(auth) > MAX_BYTES:
                return False
            c.execute("INSERT INTO usage_outbox(id,payload,auth,created,next_attempt) VALUES(?,?,?,?,?)",
                      (key, body, auth, now, now+2))
            return True

    def due(self):
        with closing(self.connect()) as c:
            return [dict(r) for r in c.execute("SELECT * FROM usage_outbox WHERE rejected IS NULL AND next_attempt<=? ORDER BY next_attempt LIMIT 20",(time.time(),))]

    def done(self, key):
        with closing(self.connect()) as c, c:
            c.execute("DELETE FROM usage_outbox WHERE id=?", (key,))

    def defer(self, row, status=None):
        with closing(self.connect()) as c, c:
            c.execute("UPDATE usage_outbox SET attempts=attempts+1,next_attempt=?,last_status=? WHERE id=?",
                      (time.time()+min(300,2**min(9,row["attempts"]+1)),status,row["id"]))

    def reject(self, key, status):
        # Keep rejected payload temporarily for diagnosis; never retry the rejected credential.
        with closing(self.connect()) as c, c:
            c.execute("UPDATE usage_outbox SET rejected=?,last_status=?,auth='' WHERE id=?",
                      (status,status,key))


def normalize(body):
    data = json.loads(body)
    if not isinstance(data, dict) or set(data) != {"events"}:
        raise ValueError("invalid analytics envelope")
    rows = data["events"]
    if not isinstance(rows, list) or not 1 <= len(rows) <= 100:
        raise ValueError("batch must contain 1..100 events")
    clean = [validate(r) for r in rows]
    if len({r["event_id"] for r in clean}) != len(clean):
        raise ValueError("duplicate event id in batch")
    return json.dumps({"events":clean},sort_keys=True,separators=(",",":")).encode(), {r["event_id"] for r in clean}


def complete_ack(r, ids):
    if r.status_code != 200:
        return False
    try:
        ack = r.json()["accepted_event_ids"]
        return isinstance(ack,list) and set(ack) == ids
    except (ValueError,TypeError,KeyError):
        return False


def permanent(status):
    return 400 <= status < 500 and status not in RETRYABLE


def install_ru_routes(app, eu_base_url, get_bearer, db_path="/opt/ru-ingress/usage_outbox.db", transport=None):
    box = Outbox(db_path)
    url = eu_base_url.rstrip("/") + "/app/events"
    timeout = httpx.Timeout(4.0, connect=2.0)

    async def forward(client, body, auth):
        return await asyncio.wait_for(client.post(url, content=body,
            headers={"Authorization":auth,"Content-Type":"application/json","X-Ingress-Route":"RU"}), timeout=4.5)

    @app.on_event("startup")
    async def start_usage():
        await run_in_threadpool(box.initialize)
        app.state.usage_worker = asyncio.create_task(worker())

    @app.on_event("shutdown")
    async def stop_usage():
        task = getattr(app.state, "usage_worker", None)
        if task:
            task.cancel()
            with suppress(asyncio.CancelledError):
                await task

    @app.post("/app/events")
    async def usage_ingress(req: Request):
        auth = get_bearer(req)
        if len(auth)>8192 or not auth[7:].strip():
            raise HTTPException(401,"invalid bearer")
        body = bytearray()
        async for part in req.stream():
            body.extend(part)
            if len(body)>MAX_BODY:
                raise HTTPException(413,"analytics payload too large")
        try:
            body,ids = normalize(body)
        except (ValueError,TypeError):
            raise HTTPException(400,"invalid analytics payload")
        if len(body)>MAX_BODY:
            raise HTTPException(413,"analytics payload too large")
        key = box.key(body,auth)
        try:
            async with httpx.AsyncClient(timeout=timeout,transport=transport) as client:
                r = await forward(client,body,auth)
            if complete_ack(r,ids):
                # EU committed the events. Cleanup failure must not invalidate its ACK.
                try:
                    await run_in_threadpool(box.done,key)
                except sqlite3.Error:
                    LOG.warning("RU usage outbox cleanup failed")
                return JSONResponse(r.json())
            if permanent(r.status_code):
                return Response(r.content,status_code=r.status_code,media_type="application/json")
        except (httpx.HTTPError,asyncio.TimeoutError):
            pass
        try:
            queued = await run_in_threadpool(box.put,body,auth)
        except sqlite3.Error:
            queued = False
        # Offline RU cannot independently verify opaque EU tokens. Never claim EU acceptance.
        # Android keeps its local events eligible for retry; RU also preserves a bounded copy.
        return JSONResponse({"detail":"EU acknowledgement pending","queued_on_ru":queued},status_code=503)

    async def worker():
        while True:
            try:
                await asyncio.sleep(2)
                rows = await run_in_threadpool(box.due)
                async with httpx.AsyncClient(timeout=timeout,transport=transport) as client:
                    for row in rows:
                        try:
                            ids = {e["event_id"] for e in json.loads(row["payload"])["events"]}
                            r = await forward(client,row["payload"],row["auth"])
                            if complete_ack(r,ids):
                                await run_in_threadpool(box.done,row["id"])
                            elif permanent(r.status_code):
                                await run_in_threadpool(box.reject,row["id"],r.status_code)
                            else:
                                await run_in_threadpool(box.defer,row,r.status_code)
                        except (httpx.HTTPError,asyncio.TimeoutError):
                            await run_in_threadpool(box.defer,row)
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                LOG.warning("RU usage worker retry: %s",type(exc).__name__)
                await asyncio.sleep(5)

