"""Nonblocking monitor FIFO: the soundcard, not inference, clocks playback."""
from collections import deque
import threading
import numpy as np


class PcmBuffer:
    def __init__(self, capacity):
        self.capacity = capacity
        self.chunks = deque()
        self.samples = 0
        self.lock = threading.Lock()

    def write(self, pcm):
        with self.lock:
            self.chunks.append(np.asarray(pcm, dtype=np.float32).reshape(-1).copy())
            self.samples += len(self.chunks[-1])
            excess = max(0, self.samples-self.capacity)
            while excess:
                head = self.chunks.popleft()
                drop = min(excess, len(head))
                if drop < len(head):
                    self.chunks.appendleft(head[drop:])
                self.samples -= drop
                excess -= drop

    def read_into(self, out):
        out.fill(0)
        with self.lock:
            pos = 0
            while self.chunks and pos < len(out):
                head = self.chunks.popleft()
                count = min(len(head), len(out)-pos)
                out[pos:pos+count] = head[:count]
                if count < len(head):
                    self.chunks.appendleft(head[count:])
                self.samples -= count
                pos += count

    def clear(self):
        with self.lock:
            self.chunks.clear()
            self.samples = 0


class PcMonitor:
    def __init__(self, device, rate, frame, buffer_seconds=0.5):
        import sounddevice as sd
        self.buffer = PcmBuffer(int(rate*buffer_seconds))
        self.stream = sd.OutputStream(device=device, samplerate=rate, channels=1,
                                      dtype="float32", blocksize=frame,
                                      callback=self.callback)

    def callback(self, outdata, frames, timing, status):
        self.buffer.read_into(outdata[:, 0])

    def start(self):
        self.stream.start()

    def write(self, pcm):
        if not self.stream.active:
            raise RuntimeError("pc_monitor_device_lost")
        self.buffer.write(pcm)

    def clear(self):
        self.buffer.clear()

    def stop(self):
        self.stream.stop()

    def close(self):
        self.stream.close()
