"""Tests of proto-inventory.py (CON-02 AC-1). Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import importlib.util
import io
import json
import os
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout

HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location("proto_inventory", os.path.join(HERE, "proto-inventory.py"))
pi = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(pi)


def service(name, *methods):
    return {"name": name, "method": [{"name": m, "inputType": ".x", "outputType": ".y"} for m in methods]}


IMAGE = {"file": [
    {"name": "google/protobuf/timestamp.proto", "package": "google.protobuf", "bufExtension": {"isImport": True}},
    {"name": "sparta/common/v1/common.proto", "package": "sparta.common.v1", "messageType": [{"name": "Empty"}]},
    {"name": "sparta/video/v1/video.proto", "package": "sparta.video.v1",
     "service": [service("VideoService", "GetHomeFeed", "Search"), service("VideoLookupService", "GetVideoSummary")]},
    {"name": "sparta/chat/v1/chat.proto", "package": "sparta.chat.v1", "service": [service("ChatService", "Send")]},
]}


class ProtoInventoryTest(unittest.TestCase):

    def test_services_and_methods_of_sparta_files_only(self):
        self.assertEqual([
            ("sparta/video/v1/video.proto", "sparta.video.v1", "VideoService", ["GetHomeFeed", "Search"]),
            ("sparta/video/v1/video.proto", "sparta.video.v1", "VideoLookupService", ["GetVideoSummary"]),
            ("sparta/chat/v1/chat.proto", "sparta.chat.v1", "ChatService", ["Send"]),
        ], pi.inventory(IMAGE))

    def test_an_import_is_left_out_even_without_the_buf_flag(self):
        image = {"file": [{"name": "google/api/annotations.proto", "service": [service("Other", "Call")]}]}
        self.assertEqual([], pi.inventory(image))

    def test_report_has_a_line_per_service_and_the_totals(self):
        text = pi.report(pi.inventory(IMAGE))
        self.assertIn("| sparta/video/v1/video.proto | sparta.video.v1.VideoService | 2 |", text)
        self.assertTrue(text.endswith("3 services, 4 methods."))

    def run_main(self, image):
        with tempfile.TemporaryDirectory() as folder:
            path = os.path.join(folder, "image.json")
            with open(path, "w", encoding="utf-8") as out:
                json.dump(image, out)
            stdout, stderr = io.StringIO(), io.StringIO()
            with redirect_stdout(stdout), redirect_stderr(stderr):
                code = pi.main([path])
            return code, stdout.getvalue(), stderr.getvalue()

    def test_main_prints_the_report(self):
        code, out, _ = self.run_main(IMAGE)
        self.assertEqual(0, code)
        self.assertIn("3 services, 4 methods.", out)

    def test_an_image_without_services_fails(self):
        code, _, err = self.run_main({"file": []})
        self.assertEqual(1, code)
        self.assertIn("No gRPC service", err)


if __name__ == "__main__":
    unittest.main()
