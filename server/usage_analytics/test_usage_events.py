import concurrent.futures
import sqlite3
import tempfile
import unittest
import uuid
from pathlib import Path
from usage_events import store_batch, validate, summary, engagement, EVENT_TYPES


def event(**updates):
    e = dict(event_id=str(uuid.uuid4()), event_type='video_started', occurred_at_ms=1796720000000, app_version='1.12', app_build=12, platform='android', camera='road', video_session_id=str(uuid.uuid4()))
    e.update(updates)
    return e


class StoreTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.db = str(Path(self.tmp.name)/'test.sqlite')
    def tearDown(self): self.tmp.cleanup()
    def count(self):
        with sqlite3.connect(self.db) as c: return c.execute('SELECT count(*) FROM app_events').fetchone()[0]
    def test_insert(self):
        e=event(); self.assertEqual(store_batch(self.db,'dev1',[e])['accepted_event_ids'],[e['event_id']]); self.assertEqual(self.count(),1)
    def test_duplicate(self):
        e=event(); store_batch(self.db,'dev1',[e]); store_batch(self.db,'dev1',[e]); self.assertEqual(self.count(),1)
    def test_device_conflict(self):
        e=event(); store_batch(self.db,'dev1',[e]); self.assertRaises(ValueError,store_batch,self.db,'dev2',[e]); self.assertEqual(self.count(),1)
    def test_payload_conflict(self):
        e=event(); store_batch(self.db,'dev1',[e]); self.assertRaises(ValueError,store_batch,self.db,'dev1',[dict(e,camera='driver')]); self.assertEqual(self.count(),1)
    def test_atomic_conflict(self):
        e=event(); store_batch(self.db,'dev1',[e]); self.assertRaises(ValueError,store_batch,self.db,'dev1',[event(),dict(e,camera='driver')]); self.assertEqual(self.count(),1)
    def test_empty_batch(self): self.assertRaises(ValueError,store_batch,self.db,'dev1',[])
    def test_oversize_batch(self): self.assertRaises(ValueError,store_batch,self.db,'dev1',[event() for _ in range(101)])
    def test_reject_raw_face(self): self.assertRaises(ValueError,validate,event(face_image='abc'))
    def test_reject_location(self): self.assertRaises(ValueError,validate,event(lat=1))
    def test_reject_bad_id(self): self.assertRaises(ValueError,validate,event(event_id='not-uuid'))
    def test_reject_bad_timestamp(self): self.assertRaises(ValueError,validate,event(occurred_at_ms=-1))
    def test_reject_unknown_type(self): self.assertRaises(ValueError,validate,event(event_type='arbitrary'))
    def test_reject_bad_camera(self): self.assertRaises(ValueError,validate,event(camera='bad'))
    def test_reject_duration(self): self.assertRaises(ValueError,validate,event(duration_ms=-1))
    def test_all_event_types(self):
        for typ in EVENT_TYPES: validate(event(event_type=typ))
    def test_missing_optional_normalization(self):
        e=event(); store_batch(self.db,'dev1',[e]); store_batch(self.db,'dev1',[dict(e,kind=None)]); self.assertEqual(self.count(),1)
    def test_concurrent_retries(self):
        e=event(); store_batch(self.db,'dev1',[e]);
        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool: list(pool.map(lambda _:store_batch(self.db,'dev1',[e]),range(12)))
        self.assertEqual(self.count(),1)
    def test_summary(self):
        e=event(); store_batch(self.db,'dev1',[e,event(event_type='video_stopped',video_session_id=e['video_session_id'],duration_ms=1000)])
        s=summary(self.db,0); self.assertEqual(s['totals']['video_sessions'],1);self.assertEqual(s['totals']['stopped_sessions'],1);self.assertEqual(s['totals']['analytics_devices'],1)
        self.assertEqual(summary(self.db,e['occurred_at_ms']+1)['totals']['events'],0)

    def test_engagement(self):
        day=86400000; base=20000*day; now=base+32*day
        events=[event(event_type='app_foreground',occurred_at_ms=base),event(event_type='app_foreground',occurred_at_ms=base+day),event(event_type='app_foreground',occurred_at_ms=base+7*day),event(event_type='trip_started',occurred_at_ms=base+day,trip_session_id='a'),event(event_type='trip_started',occurred_at_ms=base+day,trip_session_id='b'),event(event_type='app_background',occurred_at_ms=base+day,duration_ms=6000)]
        store_batch(self.db,'dev1',events)
        store_batch(self.db,'dev2',[event(event_type='app_foreground',occurred_at_ms=base)])
        with sqlite3.connect(self.db) as c:
            c.row_factory=sqlite3.Row
            r=engagement(c,base,now)
        self.assertEqual(r['retention']['1']['eligible_devices'],2)
        self.assertEqual(r['retention']['1']['returned_devices'],1)
        self.assertEqual(r['retention']['7']['rate'],0.5)
        self.assertEqual(r['retention']['30']['rate'],0.0)
        self.assertEqual(r['feature_devices']['foreground_without_trip'],1)
        self.assertEqual(r['feature_devices']['repeat_trips'],1)
        self.assertEqual(r['foreground_ms'],6000)

    def test_preview_clicks_separate_from_surface_and_recording(self):
        rows = [event(event_type='video_preview_requested', result=x) for x in ('show','hide','show','hide')]
        rows += [event(event_type=x) for x in ('video_preview_opened','video_preview_closed','video_started','video_stopped')]
        store_batch(self.db,'dev1',rows)
        store_batch(self.db,'dev1',rows)
        s=summary(self.db,0)
        counts={(r['event_type'],r['result']):r['events'] for r in s['events']}
        self.assertEqual(counts['video_preview_requested','show'],2)
        self.assertEqual(counts['video_preview_requested','hide'],2)
        self.assertEqual(counts['video_preview_opened',None],1)
        self.assertEqual(counts['video_preview_closed',None],1)
        self.assertEqual(counts['video_started',None],1)
        self.assertEqual(counts['video_stopped',None],1)

if __name__=='__main__': unittest.main()
