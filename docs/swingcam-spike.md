# Swing camera Phase 0: recording and latency test

Throwaway spike for [issue #199](https://github.com/open-flight/openflight-mobile-kmp/issues/199). It
answers two questions before the feature is built:

1. Does a phone hold 120 fps (or 60) for 30 minutes on a charger?
2. How long after impact does the Pi's `shot` event reach the phone, and does that fit in the 8 s buffer?

It exists only in debug builds: iOS Settings > Tools > "Swing camera test", and on Android a second
launcher icon, "Swing camera test". Nothing in it is meant to merge.

## What it records

- `health-*.csv`, every 10 s: fps held, frames, timestamp gaps (a gap over 1.5 frame times), thermal
  state, battery, buffer size. iOS also logs frames the camera dropped and encoder errors.
- `events-*.csv`, one row per Pi event: which stream it came from, the Pi timestamp, and how long
  before its arrival each sharp sound was heard (with its peak level). Strike, screen and floor all
  make sounds, so check the impact row against the saved clip.
- `shot-N-*.mp4` for each shot (4 s before its event, 1 s after) and `manual-*.mp4` for "Save last 5 s".

## Results

### 30-minute recording

| Phone | OS | Mode | fps held (min / median) | Dropped / gaps | Worst thermal | Battery start > end |
|---|---|---|---|---|---|---|
| iPhone 14 | iOS (debug build, 7 Dec 2026) | 1080p240 | 236.0 / 239.0 | 802 dropped of 437,388 (0.18 %), 631 gaps, 0 encode errors | serious (from 97 s on) | 100 % > 100 % (charging) |
| Android phone | not run | | | | | |

#### iPhone 14 notes (7 Dec 2026)

- Two runs back to back, both 1080p240 on the charger, phone upright, nothing moving in front of it:
  a 12-minute warm-up (21:40, 709 s) and the full run (21:53, 1828 s, 30.5 min).
- Full run: 437,388 frames in 1828 s, 239.3 fps on average. Every 10 s row held 236 fps or better
  after the first second (median 239.0). Drops were steady at about 0.4 a second, with no bursts and
  no trend as the phone warmed up.
- Thermal reached "serious" 97 s into the full run, because the phone was still warm from the
  warm-up run (which went from "nominal" to "fair" at about 6 minutes and stayed "fair"). It stayed
  "serious" for the rest of the run, never "critical", and the frame rate did not fall. iOS can
  throttle the camera at "serious" and stops it at "critical", so a hot day, direct sun or a phone
  case could still push it over. Not tested yet: a run starting cold, and a run on battery.
- The buffer held a steady 38.3 MB for 8 s at 240 fps (about 38 Mbit/s of HEVC).
- "Save last 5 s" at 1823 s, with the phone at "serious", wrote `manual-1823-*.mp4`: 5.04 s,
  1209 frames, 1920x1080, 239.2 fps, 25.4 MB. It opens and plays.
- No Pi events: the radar was not running, so both `events-*.csv` files are empty.

### Impact to `shot` event, 10 shots on the real Pi

| Phone | Transport | Min | Median | Max |
|---|---|---|---|---|
| iPhone | not run | | | |
| Android phone | not run | | | |

Go / no-go: not decided. The iPhone 14 held 240 fps for 30 minutes on the charger; Blackfish
decides. The 10-shot timing test is still to do once the radar is running.

## Proposed feature: idle at a low frame rate, go to 240 fps when a golfer is in the hitting area

Blackfish's idea (7 Dec 2026), not built in this spike. The camera runs at a low rate (30 or 60 fps)
while nobody is at the ball, and switches to 240 fps once a person stands in the hitting area. That
should save power and keep the phone cooler over a long session.

How it could work on iOS, to check before building:

- Pick a capture format that supports 240 fps and change only `activeVideoMinFrameDuration` /
  `activeVideoMaxFrameDuration` under `lockForConfiguration()`. That switches the rate without
  restarting the session or changing format, so the switch should take a few frames, not seconds.
  Android Camera2 can do the same through `CONTROL_AE_TARGET_FPS_RANGE` on a repeating request,
  but a high-speed (240) session there is a separate session type, so the switch may be slower.
- Detect the golfer on a few frames a second only (Vision `VNDetectHumanRectanglesRequest` on iOS,
  ML Kit pose or object detection on Android), inside a hitting-area box the user draws once.
- Go up as soon as a person is in the box, and come down only after they have been gone for some
  seconds, so a golfer stepping back to the bag doesn't flip it back and forth.
- The ring buffer must already be at 240 fps for the whole swing. A golfer addresses the ball for
  several seconds before swinging, so switching on arrival leaves plenty of margin; the switch must
  never happen mid-swing.
- The encoder's expected frame rate and bit rate change with the camera rate; the saved clip may
  mix rates at its start, which a player has to handle.

To measure once the 240 fps results are in: the same 30-minute run idling at the low rate, compared
with constant 240 fps on battery drain and thermal state, plus how long the switch to 240 takes.
