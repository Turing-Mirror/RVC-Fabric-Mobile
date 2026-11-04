import io
import struct
import unittest
from pc_bridge.desktop_process import read_message, write_message


class Framing(unittest.TestCase):
    def test_round_trip_multiple_messages(self):
        stream = io.BytesIO()
        messages = [{"voice": "测试", "settings": {"pitch": 3}}, {"pcm": "data"}]
        for message in messages: write_message(stream, message)
        stream.seek(0)
        self.assertEqual([read_message(stream), read_message(stream)], messages)

    def test_truncated_worker_reply_is_detected(self):
        with self.assertRaises(EOFError): read_message(io.BytesIO(b"\0\0\0\x10{}"))
        with self.assertRaises(ValueError): read_message(io.BytesIO(struct.pack("!I", 99999999)))
