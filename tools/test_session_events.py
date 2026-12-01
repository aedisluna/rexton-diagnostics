import gzip
import io
import json
import tempfile
import unittest
import zipfile
from pathlib import Path
from rexton_data.sessions import _events, events
from summarize_timeline import summarize

class SessionEventsTest(unittest.TestCase):
    def test_wrapped_export_keeps_unicode_null_and_escaped_newlines(self):
        event = {"type":"timeline_marker","value":None,"raw_text":"°C\r\n>"}
        raw = ('{"schema_version":1,"events":[\n'+json.dumps(event,ensure_ascii=False)+'\n]}\n').encode()
        self.assertEqual([event], list(_events(io.BytesIO(raw))))
    def test_gzip_and_multi_member_zip_are_read_without_merging_documents(self):
        with tempfile.TemporaryDirectory() as directory:
            p=Path(directory)/"sessions.zip"
            with zipfile.ZipFile(p,"w") as z:
                z.writestr("one.json",json.dumps({"schema_version":1,"events":[{"type":"a"}]}))
                z.writestr("two.jsonl.gz",gzip.compress(b'{"type":"b"}\n'))
                z.writestr("ignored.csv","not JSON")
            self.assertEqual([("one.json",{"type":"a"}),("two.jsonl.gz",{"type":"b"})],list(events(p)))
    def test_truncated_input_and_trailing_garbage_are_rejected(self):
        for data in [b'{"schema_version":1,"events":[\n{"type":"a"}\n',b'{"schema_version":1,"events":[\n]}\nextra']:
            with self.assertRaises(ValueError):list(_events(io.BytesIO(data)))
    def test_timeline_ignores_bulk_readings_and_retains_unknown_dtc_status(self):
        with tempfile.TemporaryDirectory() as directory:
            source=Path(directory)/"s.jsonl.gz"
            with gzip.open(source,"wt",encoding="utf-8") as f:
                for item in [{"type":"wire"},{"type":"timeline_marker","marker_id":"m","detail":"=formula","dtc_snapshot_status":"NO_VALID_READ","telemetry":[{"value":None}]}]:f.write(json.dumps(item)+"\n")
            output=Path(directory)/"out";self.assertEqual(1,summarize(source,output))
            data=json.loads((output/"timeline.json").read_text(encoding="utf-8"));self.assertIsNone(data["markers"][0]["telemetry"][0]["value"])
            self.assertIn("'=formula",(output/"timeline.csv").read_text(encoding="utf-8-sig"))
    def test_bad_source_never_installs_a_partial_report(self):
        with tempfile.TemporaryDirectory() as directory:
            source=Path(directory)/"broken.jsonl";source.write_text('{"type":"timeline_marker"}\n{broken')
            output=Path(directory)/"out"
            with self.assertRaises(ValueError):summarize(source,output)
            self.assertFalse((output/"timeline.json").exists());self.assertFalse(list(output.glob("*.tmp")))
if __name__ == "__main__":unittest.main()
