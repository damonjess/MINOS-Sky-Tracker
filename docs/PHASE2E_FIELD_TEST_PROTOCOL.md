# MINOS Phase 2E — Real-Sky Field Test Protocol

This protocol collects real outdoor evidence for MINOS Sky Observation mode.
Do not use indoor scenes, test cards, screens, or synthetic detections as sky evidence.
They do not prove real aircraft or bird recognition.

The phone stores field-test data as local CSV text only. It records no video or
pictures and sends nothing over the network.

## 1. Before you go outdoors

- Install the Phase 2E debug build on the Xiaomi 2107113SG.
- Charge the phone. Use a phone holder or steady grip. Keep the phone safe.
- Start MINOS, allow camera access, and confirm the live preview works.
- Scroll to **04 / OPERATIONS** and confirm **FIELD LOG • ON**.
- Note these facts for the report:
  - Date, local start time, and location (city / area only).
  - Weather, cloud cover, visibility, and wind.
  - App build and phone model.
- Use daylight with a clear view of the sky. Never point the camera at the sun.
- Test away from roads and obstacles. Stay aware of your surroundings.

## 2. What the app records automatically

Each session writes `session_<UTC>.csv` to the app field-test folder. Use
**EXPORT FIELD REPORT** to create `field_test_report_<UTC>.csv` and share or save it.

Rows in the CSV:

- `sample` (about once per second): mode, zoom, AI inference / decode / preparation
  time, `ai_latency_ms` (time from the AI frame to its applied result), AI FPS, AI
  interval, motion FPS, average processing time, `pss_kb` (app memory, PSS KB), camera
  confidence, global motion confidence, low-confidence flag, track counts, AI detection
  count, and unclassified motion count.
- `track` (after every applied AI frame): persistent target ID, status, observed or
  predicted state, raw class and raw model confidence, stable displayed class, class
  stability and agreement, bounding box, track age, hit and miss counts, direction,
  and camera-stale flag. `observed=true` means a fresh AI observation;
  `predicted=true` means a coasting or camera-stale projection.
- `projection` (about once per second when tracks exist): the predicted boxes shown on
  screen between AI frames. `observed=false`, `predicted=true`. These are display
  projections, not new AI observations.
- `event`: session start / end, mode change, zoom change, track created, confirmed,
  coasting, reacquired, lost, expired, dropped tentative, suppressed duplicate, lock
  acquired / released / lost, and camera-motion significant / settled / reset.

Timestamps are UTC (`timestamp_utc`). `elapsed_ms` is the monotonic phone clock and is
best for timing. Zoom changes and mode changes are logged as events, so test segments
can be separated later. If you note local clock times, match them to `timestamp_utc`
(UTC) or use the nearby `mode_change` / `zoom_change` event `elapsed_ms` values.

**EXPORT FIELD REPORT** combines every stored session (the newest 20 are kept) into one
CSV with a single header. Export at the end of the field session you want to report, or
remember that earlier sessions are included too. Keep MINOS in the foreground during a
test; if you switch apps, samples pause and continue in the same session when you
return. Sessions close on **FIELD LOG • OFF**, camera stop, or app shutdown.

The log contains detections that passed the app's normal profile rules. Raw candidates
rejected before tracking (low confidence, small boxes, duplicates) are not stored
individually; they appear only through the counters and tracking/duplicate events. This
is a known limitation for explaining missed detections.

## 3. Test sequence (about 12–15 minutes)

Keep a second clock or a notes file for **ground truth**: what you actually see with
your eyes. Only ground-truth notes let us measure accuracy, misses, and false positives.

### A. GENERAL mode (2 minutes)

1. Select **GENERAL**. Set zoom to **1.0x**.
2. Point at an open area of sky. Hold steady. If needed, pan slowly between fixed
   positions and pause for 5 s at each.
3. Watch the sky with your eyes as well as the screen.
4. In your notes, write the local time of every aircraft or bird you see, what it was,
   and roughly where it was in the sky.

### B. SKY mode (2 minutes)

1. Select **SKY**. Keep zoom at **1.0x**.
2. Repeat the same observation over the same sky area.
3. Again, note every aircraft or bird you see with local time and type.
4. If traffic is frequent, repeat A then B once more (2 minutes each), reversing the
   order, so both modes see similar sky traffic.

### C. Camera movement (about 1 minute, SKY mode)

1. Stay in **SKY** at **1.0x**.
2. Slowly pan the phone left and right, then up and down, for about 20 s.
3. Stop and hold steady for 10 s. Repeat once.
4. Watch a target if one is present: does it keep the same ID? Do boxes turn amber
   (`PRED`) and then return to green? Note the time and what you saw.

### D. Zoom (about 2 minutes, SKY mode)

1. Find an area with small distant objects (aircraft, birds, or distant clouds/features).
2. Observe 30 s at **1.0x**.
3. Tap `+` until zoom is about **2.0x** (or the next supported step) and observe 30 s.
4. Continue to a higher supported zoom (for example about 4.0x) for 30 s.
5. Tap **RESET 1.0x**. Note whether small targets became easier to see, appeared or
   disappeared, or lost their track IDs.

### E. Multiple objects (about 1 minute, when visible)

1. When two or more moving objects are in view at the same time (for example two birds,
   or a bird and an aircraft), observe for 30–60 s in SKY mode at 1.0x–2.0x.
2. Note how many real objects you can see and their approximate positions.
3. Check that each object has a separate ID and that the IDs stay stable.

### End of session

1. Tap **EXPORT FIELD REPORT**. Share it to email, cloud storage, or Files, or save it.
2. Tap **FIELD LOG • OFF** to close the session (or close the app).
3. Keep the CSV file and your ground-truth notes together.

Raw session files are also kept in app-specific storage on the phone:
`Android/data/com.example.minosskytracker/files/field_tests/` when external app storage
is available, with an internal fallback at `files/field_tests/` (visibility with
`adb run-as` on debug builds). Use **EXPORT FIELD REPORT** to retrieve the CSV in all
cases. Each row is flushed as it is written, so an interrupted session keeps its data.

## 4. Ground-truth notes template

| Local time | Seen by eye | Type (aircraft / bird / other / none) | Approx. direction and height | Mode (GENERAL / SKY) | Zoom | What MINOS showed (ID, label, box, PRED) |
|---|---|---|---|---|---|---|
|  |  |  |  |  |  |  |
|  |  |  |  |  |  |  |
|  |  |  |  |  |  |  |

Also note any false box: a box or track where you saw no real object.

## 5. How to read the CSV

- **Time to first detection:** `elapsed_ms` from `session_start` (or from when the object
  entered view in your notes) to the first `created` event, then to `confirmed`.
  For a named object, use the matching `track_id`.
- **Observed vs predicted:** `track` rows with `observed=true` are fresh AI
  observations. `predicted=true` rows are coasting or stale projections (amber `PRED`).
- **Classification accuracy:** compare `raw_class` / `stable_class` on a track with
  your ground-truth object at the same time. Count correct, wrong class, and
  `UNKNOWN` separately. Do not compute accuracy when you did not see the object.
- **Track ID consistency:** follow one `track_id` across `track` rows and `reacquired`
  events. Count how often a real object gets a new ID after a brief loss.
- **False detections per minute:** count confirmed tracks whose time interval has no
  real object in your notes, then divide by the number of minutes observed.
- **Missed objects:** objects you saw by eye with no matching track or detection.
- **AI / motion performance:** use `sample` rows (`ai_infer_ms`, `ai_decode_ms`,
  `ai_prep_ms`, `ai_fps`, `ai_interval_ms`, `motion_fps`, `avg_process_ms`).
- **Processing latency:** `ai_latency_ms` in `sample` rows: time from the AI frame to
  when its result is applied to tracking.
- **Memory:** `pss_kb` in `sample` rows. Report the average and peak for the segment in
  MB (divide KB by 1024).
- **Camera movement and stability:** look for `camera_motion_significant`,
  `camera_motion_settled`, `camera_motion_reset`, `camera_stale=true`, and `reacquired`
  events. Use `camera_confidence`, `global_motion_confidence`, `low_confidence` and
  `image_reliable` in `sample` rows for camera stability. Camera shake or pointing at
  the sun can lower `camera_confidence`.

## 6. Comparison rules

- Compare GENERAL and SKY only on similar scenes and lighting.
- Report how many aircraft and birds were truly visible in each segment.
- Do not treat a lower threshold as an improvement by itself. Report both extra true
  detections and extra false detections.
- A session with zero detections is not proof of recognition. Mark it as no targets
  observed.
- Synthetic or indoor results must be labelled synthetic. They are not field evidence.

## 7. Result summary template

Detection table (counts from your notes plus `track` / `event` rows):

| Test | Mode | Zoom | Minutes | Aircraft seen (eye) | Aircraft detected | Birds seen (eye) | Birds detected | Unknown tracks | False tracks | False / min | Time to first detection | IDs stable? | Notes |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| A | GENERAL | 1.0x |  |  |  |  |  |  |  |  |  |  |  |
| B | SKY | 1.0x |  |  |  |  |  |  |  |  |  |  |  |
| C | SKY | 1.0x |  |  |  |  |  |  |  |  |  |  |  |
| D | SKY | 1.0x–4.0x |  |  |  |  |  |  |  |  |  |  |  |
| E | SKY | 1.0x–2.0x |  |  |  |  |  |  |  |  |  |  |  |

Performance table (from `sample` rows in each segment):

| Test | Mode | AI FPS (avg) | Inference ms (avg) | Prep ms | Decode ms | Latency ms (avg) | Motion FPS | PSS MB (avg / peak) | Camera confidence (avg) | Camera stability notes |
|---|---|---|---|---|---|---|---|---|---|---|
| A | GENERAL |  |  |  |  |  |  |  |  |  |
| B | SKY |  |  |  |  |  |  |  |  |  |
| C | SKY |  |  |  |  |  |  |  |  |  |
| D | SKY |  |  |  |  |  |  |  |  |  |
| E | SKY |  |  |  |  |  |  |  |  |  |
