# Scan probe (live phone scanning, step L1)

A test tool, not a feature. The companion's **debug** build has a "Developer: Scan probe" card at the bottom of the
printers page. It sends pictures to `receiver.py` on a computer:

- **Turntable** takes full-size JPEG stills with the phone's own camera (CameraX). No ARCore, no pose: the computer
  solves the cameras (COLMAP).
- **Continuous** streams ARCore keyframes (JPEG of the CPU image, pose, intrinsics, optionally depth).

Release builds contain neither the probe, the camera permission, CameraX nor ARCore.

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
| `frames/NNNNN.jpg` | the keyframes, as the camera gives them (a Turntable still keeps its EXIF; `rotationDegrees` in its line says the turn to upright) |
| `poses.jsonl` | one line a keyframe: the phone's header (timestamps, pose, intrinsics, tracking) and arrival time |
| `intrinsics.jsonl` | CPU image and GPU texture intrinsics per keyframe |
| `depth/NNNNN.depth16`, `.conf8` | raw 16-bit depth in millimetres (phone byte order) and 8-bit confidence; sizes are in the pose line |
| `discarded/` | frames the phone took back (Undo, a step captured again), moved here with their depth, never deleted. **Tools must use `frames/` only**; `poses.jsonl` and `intrinsics.jsonl` still have their lines |
| `events.jsonl` | hello (all camera configurations), loop marks, drift, still (turntable), discard, finish, end |
| `summary.json` | frames, discarded, kept, fps, Mbit/s per stream, JPEG size min/median/max, latency jitter, drift. Rewritten about once a second while the phone is connected, at once on finish, and at the end |

Latency jitter is how much `arrival - phone time` varies; the two clocks are not synchronized, so no absolute latency
is measured.

## Messages (protocol 2)

Binary: keyframes. A Turntable still's header has `"mode":"turntable"`, `height`, `step`, `"source":"camerax"`,
`"tracking":"NONE"` and **no `pose`**. Its `intrinsics` are for the JPEG's stored pixels and come from
`intrinsicsSource`: `lens_intrinsic_calibration` (the phone's own lens calibration) or `focal_length_and_sensor_size`;
`intrinsicsVerified` is false, since neither has been checked against a measurement. `capture` holds what the camera
reported (exposure, ISO, focus distance, locks). A missing pose needs no new protocol number; sessions written before
read as they did. Tools that need poses (such as the L2 study's `select_frames.py` and `pose_health.py`) do not work
on a Turntable session as they are.

Text from the phone: `hello`, `mark`, `drift`, `still`, `discard` (`seq`), `finish` (the plan's steps), `end`.

Text from the receiver: `{"type":"ack","seq":s,"stored":n,"discarded":d}` after each keyframe, and
`{"type":"finished","stored":n,"discarded":d}` for `finish`. `stored` counts every frame written (not fsynced),
`discarded` those moved aside. The session stays open after `finish`; only `end` or closing ends it.

## On the phone

1. Developer, Scan probe. Allow the camera (asked once). The settings button (top right) holds the receiver's
   `host:port` (local or Tailscale addresses only), the still size (Turntable) or camera configuration (Continuous) and
   the rest.
2. **Turntable** (default): the phone stays still on a stand, the object turns by numbered marks. Start, then Capture at
   each mark (or a volume key), at each height in turn. Focus, exposure and white balance are held from the first still
   of a height (a setting). Undo, Skip, and a tap on the info row to capture a step again.
   Finish shows what was kept; Done ends the session. The phone's own record of the steps (no pictures) is
   `files/scanprobe/session-*.json`.
3. **Continuous:** walk around the object, Start.
4. Mark start with the phone against a fixed stop, orbit the object for 30 to 60 s, put the phone back against the
   stop, Mark end. The drift shown includes how exactly the phone was put back; repeat with the phone left still on the
   stop for a baseline.
5. Stop.

If the connection is lost there is no reconnect: end the session and start a new one.

Over USB instead of Wi-Fi: `adb reverse tcp:8765 tcp:8765`, then type `127.0.0.1:8765`. Such a run measures the USB
link, not Wi-Fi.

In Continuous a keyframe is taken when the phone has moved or turned enough, no more often than the rate, and sharp enough. If the
phone's encoder or the network falls behind, keyframes are dropped and counted.

The phone also logs what the screen shows, once a second, and every event, to `files/scanprobe/run-*.jsonl` in the app's
own storage. For the test copy (a debuggable build):

    adb shell run-as com.nozzleitall.app.companion.devtest ls files/scanprobe
    adb exec-out run-as com.nozzleitall.app.companion.devtest cat files/scanprobe/<name> > <name>
