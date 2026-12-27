#!/usr/bin/env python3
"""Desktop receiver for the companion's Scan probe (live phone scanning, step L1).

One plain WebSocket, no authentication and no encryption: run it only on your own network, and stop it when done.
Standard library only (the WebSocket server below is the minimum of RFC 6455 that the probe needs).

    python3 receiver.py [--host 0.0.0.0] [--port 8765] [--out scan-sessions]
    python3 receiver.py --self-test
"""
import argparse
import asyncio
import base64
import datetime
import hashlib
import json
import os
import statistics
import struct
import sys
import tempfile
import time
import zlib

GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
MAGIC = b"NSP1"
MAX_MESSAGE = 32 * 1024 * 1024
MAX_PLANE = 16 * 1024 * 1024
TEXT, BINARY, CLOSE, PING, PONG = 1, 2, 8, 9, 10


class ProtocolError(Exception):
    pass


# ---------------------------------------------------------------- WebSocket

def accept_key(key):
    return base64.b64encode(hashlib.sha1((key + GUID).encode()).digest()).decode()


def mask_bytes(data, mask):
    if not data:
        return b""
    repeated = (mask * (len(data) // 4 + 1))[:len(data)]
    return (int.from_bytes(data, "big") ^ int.from_bytes(repeated, "big")).to_bytes(len(data), "big")


def frame(opcode, payload, masked=False, fin=True):
    head = bytearray([(0x80 if fin else 0) | opcode])
    bit = 0x80 if masked else 0
    n = len(payload)
    if n < 126:
        head.append(bit | n)
    elif n < 65536:
        head.append(bit | 126)
        head += struct.pack(">H", n)
    else:
        head.append(bit | 127)
        head += struct.pack(">Q", n)
    if masked:
        mask = os.urandom(4)
        return bytes(head) + mask + mask_bytes(payload, mask)
    return bytes(head) + payload


async def read_frame(reader, need_mask):
    first, second = await reader.readexactly(2)
    if first & 0x70:
        raise ProtocolError("reserved bits set")
    fin, opcode = bool(first & 0x80), first & 0x0F
    masked, n = bool(second & 0x80), second & 0x7F
    if n == 126:
        n = struct.unpack(">H", await reader.readexactly(2))[0]
    elif n == 127:
        n = struct.unpack(">Q", await reader.readexactly(8))[0]
    if n > MAX_MESSAGE:
        raise ProtocolError("frame too large")
    if need_mask and not masked:
        raise ProtocolError("client frame not masked")
    if opcode >= 8 and (n > 125 or not fin):
        raise ProtocolError("bad control frame")
    mask = await reader.readexactly(4) if masked else None
    payload = await reader.readexactly(n)
    return fin, opcode, mask_bytes(payload, mask) if mask else payload


async def messages(reader, writer):
    """Yields (opcode, payload) for each whole text or binary message, answering pings; ends at close."""
    kind, parts, size = None, [], 0
    while True:
        fin, opcode, payload = await read_frame(reader, need_mask=True)
        if opcode == CLOSE:
            writer.write(frame(CLOSE, payload[:2]))
            await writer.drain()
            return
        if opcode == PING:
            writer.write(frame(PONG, payload))
            await writer.drain()
            continue
        if opcode == PONG:
            continue
        if opcode in (TEXT, BINARY):
            if kind is not None:
                raise ProtocolError("new message inside a fragmented one")
            kind = opcode
        elif opcode != 0 or kind is None:
            raise ProtocolError("unexpected opcode %d" % opcode)
        parts.append(payload)
        size += len(payload)
        if size > MAX_MESSAGE:
            raise ProtocolError("message too large")
        if fin:
            yield kind, b"".join(parts)
            kind, parts, size = None, [], 0


async def handshake(reader, writer):
    request = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 10)
    lines = request.decode("latin-1").split("\r\n")
    headers = {k.strip().lower(): v.strip() for k, _, v in (l.partition(":") for l in lines[1:]) if k}
    key = headers.get("sec-websocket-key")
    if not lines[0].startswith("GET ") or headers.get("upgrade", "").lower() != "websocket" or not key:
        writer.write(b"HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        await writer.drain()
        raise ProtocolError("not a WebSocket request")
    writer.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                  "Sec-WebSocket-Accept: %s\r\n\r\n" % accept_key(key)).encode())
    await writer.drain()


# ---------------------------------------------------------------- session and statistics

def parse_keyframe(message):
    """(header, jpeg, depth_compressed, confidence_compressed, header_length)."""
    if len(message) < 8 or message[:4] != MAGIC:
        raise ProtocolError("not a keyframe message")
    n = struct.unpack(">I", message[4:8])[0]
    if 8 + n > len(message):
        raise ProtocolError("header longer than the message")
    header = json.loads(message[8:8 + n].decode("utf-8"))
    if not isinstance(header, dict):
        raise ProtocolError("header is not an object")
    at, parts = 8 + n, []
    for name in ("jpegBytes", "depthBytes", "confidenceBytes"):
        size = header.get(name, 0)
        if not isinstance(size, int) or size < 0 or at + size > len(message):
            raise ProtocolError("bad " + name)
        parts.append(message[at:at + size])
        at += size
    if at != len(message):
        raise ProtocolError("bytes left over")
    return header, parts[0], parts[1], parts[2], n


def inflate(data):
    d = zlib.decompressobj()
    out = d.decompress(data, MAX_PLANE)
    if d.unconsumed_tail or not d.eof:
        raise ProtocolError("depth data too large or cut short")
    return out


def percentile(values, q):
    ordered = sorted(values)
    return ordered[min(len(ordered) - 1, int(round(q * (len(ordered) - 1))))]


def jitter(arrivals, phone_ns):
    """How much the delay from the phone's time to arrival varies, in ms. The two clocks' offset cancels out."""
    if len(arrivals) < 2:
        return None
    delay = [(a - p) / 1e6 for a, p in zip(arrivals, phone_ns)]
    above = [d - min(delay) for d in delay]
    return {"stdDevMs": statistics.pstdev(delay), "p95AboveFastestMs": percentile(above, 0.95),
            "maxAboveFastestMs": max(above),
            "meanStepMs": statistics.fmean(abs(b - a) for a, b in zip(delay, delay[1:]))}


class Stats:
    def __init__(self):
        self.arrivals, self.captured, self.sent, self.jpeg_sizes = [], [], [], []
        self.bytes = {"header": 0, "jpeg": 0, "depth": 0, "confidence": 0}
        self.depth_frames = 0
        self.missing = 0
        self.last_seq = None
        self.tracking = {}
        self.drifts = []
        self.phone_end = None
        self.discarded = 0

    def add(self, header, jpeg_len, depth_len, conf_len, header_len, arrival_ns):
        self.arrivals.append(arrival_ns)
        self.captured.append(header.get("timestampNs"))
        self.sent.append(header.get("sentNs"))
        self.jpeg_sizes.append(jpeg_len)
        for name, n in (("header", header_len + 8), ("jpeg", jpeg_len), ("depth", depth_len), ("confidence", conf_len)):
            self.bytes[name] += n
        if depth_len:
            self.depth_frames += 1
        seq = header.get("seq")
        if isinstance(seq, int):
            if self.last_seq is not None and seq > self.last_seq + 1:
                self.missing += seq - self.last_seq - 1
            self.last_seq = seq
        state = str(header.get("tracking"))
        self.tracking[state] = self.tracking.get(state, 0) + 1

    def summary(self):
        n = len(self.arrivals)
        seconds = (self.arrivals[-1] - self.arrivals[0]) / 1e9 if n > 1 else 0.0
        # The first frame's bytes start the clock, so rates are over the frames after it.
        mbit = {k: (v * (n - 1) / n) * 8 / seconds / 1e6 if seconds > 0 else 0.0 for k, v in self.bytes.items()}
        mbit["total"] = sum(mbit.values())

        def paired(times):
            both = [(a, t) for a, t in zip(self.arrivals, times) if isinstance(t, int)]
            return jitter([a for a, _ in both], [t for _, t in both])

        sizes = self.jpeg_sizes
        return {
            "frames": n, "discarded": self.discarded, "kept": n - self.discarded, "depthFrames": self.depth_frames, "seconds": seconds,
            "fps": (n - 1) / seconds if seconds > 0 else 0.0,
            "bytes": dict(self.bytes), "mbitPerSecond": mbit,
            "jpegBytes": {"min": min(sizes), "median": statistics.median(sizes), "max": max(sizes)} if sizes else None,
            "latencyJitterFromCapture": paired(self.captured), "latencyJitterFromSend": paired(self.sent),
            "missingSequenceNumbers": self.missing, "tracking": self.tracking,
            "drift": self.drifts, "phoneCounts": self.phone_end,
        }


class Session:
    def __init__(self, root):
        stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
        os.makedirs(root, exist_ok=True)
        number = 0
        while True:
            self.folder = os.path.join(root, stamp + ("-%d" % number if number else ""))
            try:
                os.mkdir(self.folder)
                break
            except FileExistsError:
                number += 1
        os.mkdir(os.path.join(self.folder, "frames"))
        self.stats = Stats()
        self.poses = open(os.path.join(self.folder, "poses.jsonl"), "w")
        self.intrinsics = open(os.path.join(self.folder, "intrinsics.jsonl"), "w")
        self.events = open(os.path.join(self.folder, "events.jsonl"), "w")
        self.index = 0
        self.kept = {}  # the phone's sequence number -> file name, while the frame is in frames/
        self.dirty = True

    def keyframe(self, message, arrival_ns):
        header, jpeg, depth, conf, header_len = parse_keyframe(message)
        name = "%05d" % self.index
        self.index += 1
        with open(os.path.join(self.folder, "frames", name + ".jpg"), "wb") as f:
            f.write(jpeg)
        for data, suffix in ((depth, ".depth16"), (conf, ".conf8")):
            if data:
                os.makedirs(os.path.join(self.folder, "depth"), exist_ok=True)
                with open(os.path.join(self.folder, "depth", name + suffix), "wb") as f:
                    f.write(inflate(data))
        self.poses.write(json.dumps(dict(header, file="frames/%s.jpg" % name, arrivalNs=arrival_ns)) + "\n")
        self.intrinsics.write(json.dumps({"file": "frames/%s.jpg" % name, "configId": header.get("configId"),
                                          "image": header.get("intrinsics"),
                                          "texture": header.get("textureIntrinsics")}) + "\n")
        self.poses.flush()
        self.intrinsics.flush()
        self.stats.add(header, len(jpeg), len(depth), len(conf), header_len, arrival_ns)
        self.dirty = True
        seq = header.get("seq")
        if not isinstance(seq, int):
            return None
        self.kept[seq] = name
        return self.answer("ack", seq=seq)

    def answer(self, kind, **more):
        return json.dumps(dict(more, type=kind, stored=self.index, discarded=self.stats.discarded))

    def discard(self, seq):
        """Moves a frame the phone took back out of frames/; nothing is deleted."""
        name = self.kept.pop(seq, None) if isinstance(seq, int) else None
        if name is None:
            print("discard of an unknown or already discarded frame: %r" % (seq,), flush=True)
            return
        os.makedirs(os.path.join(self.folder, "discarded"), exist_ok=True)
        for folder, suffix in (("frames", ".jpg"), ("depth", ".depth16"), ("depth", ".conf8")):
            source = os.path.join(self.folder, folder, name + suffix)
            if os.path.exists(source):
                os.replace(source, os.path.join(self.folder, "discarded", name + suffix))
        self.stats.discarded += 1
        self.dirty = True

    def write_summary(self):
        """Whole or as it was, so that a killed receiver leaves a readable one."""
        summary = self.stats.summary()
        path = os.path.join(self.folder, "summary.json")
        with open(path + ".tmp", "w") as f:
            json.dump(summary, f, indent=2)
        os.replace(path + ".tmp", path)
        self.dirty = False
        return summary

    def event(self, text, arrival_ns):
        data = json.loads(text)
        if not isinstance(data, dict):
            raise ProtocolError("event is not an object")
        self.events.write(json.dumps(dict(data, arrivalNs=arrival_ns)) + "\n")
        self.events.flush()
        kind = data.get("type")
        self.dirty = True
        if kind == "discard":
            self.discard(data.get("seq"))
        elif kind == "finish":
            self.write_summary()
            return self.answer("finished")
        elif kind == "drift":
            self.stats.drifts.append({k: v for k, v in data.items() if k != "type"})
            print("loop closure: position %.1f mm, rotation %.2f deg, path %.2f m" %
                  (data.get("positionMm", 0), data.get("rotationDeg", 0), data.get("pathMm", 0) / 1000), flush=True)
        elif kind == "end":
            self.stats.phone_end = {k: v for k, v in data.items() if k != "type"}
        elif kind == "hello":
            print("phone %s, configuration %s, depth %s" %
                  (data.get("phone"), (data.get("config") or {}).get("id"), data.get("depth")), flush=True)
        return None

    def close(self):
        summary = self.write_summary()
        for f in (self.poses, self.intrinsics, self.events):
            f.close()
        return summary


def live_line(stats):
    s = stats.summary()
    if not s["frames"]:
        return "no keyframes yet"
    j = s["latencyJitterFromSend"]
    return ("frames %d  %.1f fps  %.2f Mbit/s (jpeg %.2f, depth %.2f, conf %.2f)  jpeg median %d kB  jitter %s ms" %
            (s["frames"], s["fps"], s["mbitPerSecond"]["total"], s["mbitPerSecond"]["jpeg"],
             s["mbitPerSecond"]["depth"], s["mbitPerSecond"]["confidence"], s["jpegBytes"]["median"] / 1000,
             "%.1f" % j["stdDevMs"] if j else "-"))


async def serve_client(reader, writer, root, finished=None):
    peer = writer.get_extra_info("peername")
    session = None
    printer = None

    async def tell():
        while True:
            await asyncio.sleep(1)
            print(live_line(session.stats), flush=True)
            if session.dirty:
                session.write_summary()

    try:
        await handshake(reader, writer)
        session = Session(root)
        print("connected: %s, writing to %s" % (peer, session.folder), flush=True)
        printer = asyncio.create_task(tell())
        async for opcode, payload in messages(reader, writer):
            arrival = time.monotonic_ns()
            if opcode == BINARY:
                answer = session.keyframe(payload, arrival)
            else:
                answer = session.event(payload.decode("utf-8"), arrival)
            if answer:
                writer.write(frame(TEXT, answer.encode()))
                await writer.drain()
    except (ProtocolError, ValueError, zlib.error, asyncio.TimeoutError, asyncio.LimitOverrunError) as e:
        print("dropped %s: %s" % (peer, e), flush=True)
    except (asyncio.IncompleteReadError, ConnectionError):
        print("connection lost: %s" % (peer,), flush=True)
    finally:
        if printer:
            printer.cancel()
        writer.close()
        if session:
            summary = session.close()
            print("session finished: %s\n%s" % (session.folder, json.dumps(summary, indent=2)), flush=True)
            if finished is not None:
                finished.append((session.folder, summary))


# ---------------------------------------------------------------- self-test

def make_keyframe(seq, jpeg, depth, conf, timestamp_ns):
    packed_depth = zlib.compress(depth, 1) if depth else b""
    packed_conf = zlib.compress(conf, 1) if conf else b""
    header = json.dumps({"type": "keyframe", "seq": seq, "timestampNs": timestamp_ns, "sentNs": timestamp_ns,
                         "tracking": "TRACKING", "jpegBytes": len(jpeg), "depthBytes": len(packed_depth),
                         "confidenceBytes": len(packed_conf), "intrinsics": {"fx": 1, "width": 640}}).encode()
    return MAGIC + struct.pack(">I", len(header)) + header + jpeg + packed_depth + packed_conf


async def self_test():
    def check(what, ok):
        if not ok:
            raise AssertionError(what)
        print("ok: " + what)

    check("RFC 6455 accept key", accept_key("dGhlIHNhbXBsZSBub25jZQ==") == "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")

    # The statistics on numbers worked out by hand: 3 frames 0.5 s apart, the middle one 10 ms late.
    st = Stats()
    for i, (seq, size) in enumerate(((0, 1000), (1, 3000), (4, 2000))):
        st.add({"seq": seq, "timestampNs": i * 500_000_000, "sentNs": i * 500_000_000, "tracking": "TRACKING"},
               size, 0, 0, 92, 7_000_000_000 + i * 500_000_000 + (10_000_000 if i == 1 else 0))
    s = st.summary()
    check("frames and fps", s["frames"] == 3 and abs(s["fps"] - 2.0) < 1e-9)
    check("JPEG min, median, max", s["jpegBytes"] == {"min": 1000, "median": 2000, "max": 3000})
    check("JPEG Mbit/s", abs(s["mbitPerSecond"]["jpeg"] - 6000 * 2 / 3 * 8 / 1e6) < 1e-12)
    j = s["latencyJitterFromSend"]
    check("jitter", abs(j["maxAboveFastestMs"] - 10) < 1e-9 and abs(j["meanStepMs"] - 10) < 1e-9
          and abs(j["stdDevMs"] - statistics.pstdev([0, 10, 0])) < 1e-9)
    check("missing sequence numbers", s["missingSequenceNumbers"] == 2)

    with tempfile.TemporaryDirectory() as root:
        done = []
        server = await asyncio.start_server(lambda r, w: serve_client(r, w, root, done), "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]
        reader, writer = await asyncio.open_connection("127.0.0.1", port)
        writer.write(b"GET / HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                     b"Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n")
        answer = await reader.readuntil(b"\r\n\r\n")
        check("handshake", answer.startswith(b"HTTP/1.1 101") and b"s3pPLMBiTxaQ9kYGzzhZRbK+xOo=" in answer)

        def send(opcode, payload, fin=True):
            writer.write(frame(opcode, payload, masked=True, fin=fin))

        async def reply():
            _, opcode, payload = await asyncio.wait_for(read_frame(reader, need_mask=False), 5)
            check("a text reply", opcode == TEXT)
            return json.loads(payload)

        send(TEXT, json.dumps({"type": "hello", "phone": "fake", "config": {"id": "c"}, "depth": True}).encode())
        jpegs = [b"\xff\xd8" + bytes([i]) * n + b"\xff\xd9" for i, n in enumerate((10, 300, 70000))]
        depth, conf = struct.pack("<4H", 100, 200, 300, 400), bytes([1, 2, 3, 4])
        for i, jpeg in enumerate(jpegs):
            message = make_keyframe(i, jpeg, depth if i == 1 else b"", conf if i == 1 else b"", i * 100_000_000)
            if i == 2:
                send(BINARY, message[:1000], fin=False)
                send(PING, b"hi")
                send(0, message[1000:])
            else:
                send(BINARY, message)
            await writer.drain()
            if i == 2:
                _, opcode, payload = await read_frame(reader, need_mask=False)
                check("ping answered inside a fragmented message", opcode == PONG and payload == b"hi")
            check("ack for frame %d" % i, await reply() == {"type": "ack", "seq": i, "stored": i + 1, "discarded": 0})
            await asyncio.sleep(0.05)
        send(TEXT, json.dumps({"type": "drift", "positionMm": 4.5, "rotationDeg": 1.0, "pathMm": 900.0}).encode())
        send(TEXT, json.dumps({"type": "end", "sent": 3, "dropped": 0}).encode())
        send(CLOSE, struct.pack(">H", 1000))
        await writer.drain()
        _, opcode, _ = await read_frame(reader, need_mask=False)
        check("close answered", opcode == CLOSE)
        for _ in range(100):
            if done:
                break
            await asyncio.sleep(0.02)
        folder, summary = done[0]
        writer.close()
        server.close()
        await server.wait_closed()

        def read(*parts):
            with open(os.path.join(folder, *parts), "rb") as f:
                return f.read()

        check("frames written as sent", [read("frames", "%05d.jpg" % i) for i in range(3)] == jpegs)
        check("depth and confidence written", read("depth", "00001.depth16") == depth and read("depth", "00001.conf8") == conf)
        check("poses and intrinsics lines", len(read("poses.jsonl").splitlines()) == 3 and len(read("intrinsics.jsonl").splitlines()) == 3)
        saved = json.loads(read("summary.json"))
        check("summary.json", saved["frames"] == 3 and saved["depthFrames"] == 1 and saved["drift"][0]["positionMm"] == 4.5
              and saved["phoneCounts"] == {"sent": 3, "dropped": 0} and saved["jpegBytes"]["max"] == 70004
              and saved == json.loads(json.dumps(summary)))

    with tempfile.TemporaryDirectory() as root:
        done = []
        server = await asyncio.start_server(lambda r, w: serve_client(r, w, root, done), "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]
        reader, writer = await asyncio.open_connection("127.0.0.1", port)
        writer.write(b"GET / HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                     b"Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n")
        await reader.readuntil(b"\r\n\r\n")

        async def answer_to(opcode, payload):
            writer.write(frame(opcode, payload, masked=True))
            await writer.drain()
            _, got, data = await asyncio.wait_for(read_frame(reader, need_mask=False), 5)
            check("a text reply", got == TEXT)
            return json.loads(data)

        # A turntable frame has no pose when the camera was not tracking; make_keyframe's header has none either.
        plane = struct.pack("<H", 7)
        for i in (0, 1):
            ack = await answer_to(BINARY, make_keyframe(i, b"jpeg%d" % i, plane if i == 0 else b"", b"", i))
            check("pose-less keyframe %d stored" % i, ack == {"type": "ack", "seq": i, "stored": i + 1, "discarded": 0})
        for seq in (0, 0, 99, "x", None):
            writer.write(frame(TEXT, json.dumps({"type": "discard", "seq": seq}).encode(), masked=True))
        finished = await answer_to(TEXT, json.dumps({"type": "finish"}).encode())
        check("finish answered, bad discards survived", finished == {"type": "finished", "stored": 2, "discarded": 1})
        folder = os.path.join(root, os.listdir(root)[0])

        def have(*parts):
            return os.path.exists(os.path.join(folder, *parts))

        check("discard moves the frame and its depth", have("discarded", "00000.jpg") and have("discarded", "00000.depth16")
              and not have("frames", "00000.jpg") and not have("depth", "00000.depth16") and have("frames", "00001.jpg"))
        with open(os.path.join(folder, "summary.json")) as f:
            saved = json.load(f)
        check("summary.json while still connected", not done and saved["frames"] == 2 and saved["discarded"] == 1 and saved["kept"] == 1)
        ack = await answer_to(BINARY, make_keyframe(2, b"again", b"", b"", 2))
        check("capture goes on after finish", ack == {"type": "ack", "seq": 2, "stored": 3, "discarded": 1})
        # The connection drops without a close.
        writer.close()
        for _ in range(200):
            if done:
                break
            await asyncio.sleep(0.02)
        server.close()
        await server.wait_closed()
        with open(os.path.join(folder, "summary.json")) as f:
            saved = json.load(f)
        check("summary written when the client drops", done and saved["frames"] == 3 and saved["kept"] == 2)

    # A Turntable still from the phone's own camera (CameraX): no pose, no texture intrinsics, protocol 2 as before.
    with tempfile.TemporaryDirectory() as root:
        session = Session(root)
        header = {"type": "keyframe", "mode": "turntable", "height": 1, "step": 1, "seq": 0, "timestampNs": 1, "sentNs": 2,
                  "tracking": "NONE", "source": "camerax", "rotationDegrees": 90, "intrinsicsVerified": False,
                  "intrinsics": {"fx": 2500.0, "fy": 2500.0, "cx": 2000.0, "cy": 1500.0, "width": 4000, "height": 3000},
                  "jpegBytes": 4, "depthBytes": 0, "confidenceBytes": 0}
        text = json.dumps(header).encode()
        ack = json.loads(session.keyframe(MAGIC + struct.pack(">I", len(text)) + text + b"jpeg", 5))
        summary = session.close()
        with open(os.path.join(session.folder, "poses.jsonl")) as f:
            line = json.loads(f.read())
        with open(os.path.join(session.folder, "intrinsics.jsonl")) as f:
            lens = json.loads(f.read())
        check("camera still without a pose stored and confirmed", ack["type"] == "ack" and ack["stored"] == 1 and summary["kept"] == 1
              and "pose" not in line and line["source"] == "camerax" and lens["image"]["width"] == 4000 and lens["texture"] is None)

    for bad in (b"junk", MAGIC + struct.pack(">I", 50) + b"{}", make_keyframe(0, b"a", b"", b"", 0) + b"x"):
        try:
            parse_keyframe(bad)
        except (ProtocolError, ValueError):
            continue
        raise AssertionError("a bad message was taken")
    print("ok: bad messages refused")
    print("self-test passed")


async def serve(host, port, root):
    server = await asyncio.start_server(lambda r, w: serve_client(r, w, root), host, port)
    print("listening on ws://%s:%d, sessions under %s (Ctrl+C to stop)" % (host, port, os.path.abspath(root)), flush=True)
    async with server:
        await server.serve_forever()


def main():
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--host", default="0.0.0.0", help="address to listen on (default: all)")
    p.add_argument("--port", type=int, default=8765)
    p.add_argument("--out", default="scan-sessions", help="folder the sessions are written under")
    p.add_argument("--self-test", action="store_true")
    a = p.parse_args()
    try:
        asyncio.run(self_test() if a.self_test else serve(a.host, a.port, a.out))
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
