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
| iPhone | not run | | | | | |
| Android phone | not run | | | | | |

### Impact to `shot` event, 10 shots on the real Pi

| Phone | Transport | Min | Median | Max |
|---|---|---|---|---|
| iPhone | not run | | | |
| Android phone | not run | | | |

Go / no-go: not decided.
