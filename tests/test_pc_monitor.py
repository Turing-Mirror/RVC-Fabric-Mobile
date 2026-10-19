import unittest
import numpy as np
from pc_bridge.pc_monitor import PcmBuffer


class Monitor(unittest.TestCase):
    def test_fifo_partial_read_no_repeat_and_silence_on_empty(self):
        buffer = PcmBuffer(100)
        buffer.write(np.arange(7))
        out = np.empty(4, dtype=np.float32)
        buffer.read_into(out)
        np.testing.assert_array_equal(out, [0, 1, 2, 3])
        buffer.read_into(out)
        np.testing.assert_array_equal(out, [4, 5, 6, 0])
        buffer.read_into(out)
        np.testing.assert_array_equal(out, [0, 0, 0, 0])

    def test_backlog_bounded_and_clear_removes_old_audio(self):
        buffer = PcmBuffer(4)
        buffer.write(np.arange(8))
        out = np.empty(4, dtype=np.float32)
        buffer.read_into(out)
        np.testing.assert_array_equal(out, [4, 5, 6, 7])
        buffer.write(np.ones(4))
        buffer.clear()
        buffer.read_into(out)
        np.testing.assert_array_equal(out, [0, 0, 0, 0])
