# Scan probe (live phone scanning, step L1)

A test tool, not a feature. The companion's **debug** build has a "Developer: Scan probe" card at the bottom of the
printers page. It streams ARCore keyframes (JPEG of the CPU image, pose, intrinsics, optionally depth) to
`receiver.py` on a computer. Release builds contain neither the probe nor ARCore.

The connection is a plain `ws://` WebSocket with no authentication or encryption. Use your own network, and stop the
receiver when done. Discovery, pairing and TLS belong to step L3.

## Receiver

Python 3, standard library only.

    python3 tools/scanprobe/receiver.py --port 8765 --out scan-sessions
    python3 tools/scanprobe/receiver.py --self-test

It listens on all addresses by default (`--host` narrows it); the computer's firewall must let the port in. Each
connection writes `scan-sessions/<date-time>/`:

| file | holds |
|---|---|
| `frames/NNNNN.jpg` | the keyframes, unrotated as the camera gives them |
| `poses.jsonl` | one line a keyframe: the phone's header (timestamps, pose, intrinsics, tracking) and arrival time |
| `intrinsics.jsonl` | CPU image and GPU texture intrinsics per keyframe |
| `depth/NNNNN.depth16`, `.conf8` | raw 16-bit depth in millimetres (phone byte order) and 8-bit confidence; sizes are in the pose line |
| `events.jsonl` | hello (all camera configurations), loop marks, drift, end |
| `summary.json` | frames, fps, Mbit/s per stream, JPEG size min/median/max, latency jitter, drift |

Latency jitter is how much `arrival - phone time` varies; the two clocks are not synchronized, so no absolute latency
is measured.

## On the phone

1. Developer, Scan probe. The screen shows ARCore availability.
2. "Allow the camera and read what ARCore offers": the depth answers and the camera configurations appear.
3. Choose a configuration, type the computer's `host:port` (local or Tailscale addresses only), Start.
4. Mark start with the phone against a fixed stop, orbit the object for 30 to 60 s, put the phone back against the
   stop, Mark end. The drift shown includes how exactly the phone was put back; repeat with the phone left still on the
   stop for a baseline.
5. Stop.

Over USB instead of Wi-Fi: `adb reverse tcp:8765 tcp:8765`, then type `127.0.0.1:8765`. Such a run measures the USB
link, not Wi-Fi.

A keyframe is taken when the phone has moved or turned enough, no more often than the rate, and sharp enough. If the
phone's encoder or the network falls behind, keyframes are dropped and counted.

The phone also logs what the screen shows, once a second, and every event, to `files/scanprobe/run-*.jsonl` in the app's
own storage. For the test copy (a debuggable build):

    adb shell run-as com.nozzleitall.app.companion.devtest ls files/scanprobe
    adb exec-out run-as com.nozzleitall.app.companion.devtest cat files/scanprobe/<name> > <name>
