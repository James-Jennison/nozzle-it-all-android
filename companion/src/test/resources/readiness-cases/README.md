# Readiness cases shared with NIA Desktop

These files say when a Snapmaker U1 may be sent a start for a file, and what a prepared G-code file says about
itself. The phone (`jobs/Readiness.kt`) and NIA Desktop (`read_gcode_facts()` and `start_blocker()` in
`src/slic3r/Utils/U1JobJournal.cpp`) must give the same answers.

| File | Cases | What each case holds |
|---|---|---|
| `u1-start.json` | 36 | the file's facts, the printer's status as Moonraker reports it, the filament-to-toolhead map, whether a start is asked, and the refusal expected (`kind` uses the desktop's names) |
| `gcode-facts.json` | 13 | a file's text, and the model, nozzles and commands read from it |

`source` in each case is `desktop test` when it was taken from the desktop's own tests
(`tests/slic3rutils/test_u1_job_journal.cpp`), or `added for the phone`.

## How they were checked against the desktop

On 18 November 2026 the two desktop functions were copied unchanged from the desktop's source (commit `098d83432f`)
into a small program, compiled on GTHost against Boost 1.84 and the desktop's own JSON library, and run on every
case here: 49 cases, none differed. The program is kept with the reports, in `report/companion/readiness-check/`.
The desktop's test suite does not read these files yet.

## Where the phone differs, on purpose

A sliced nozzle written as `nan` in the file: the desktop reads it and lets the start through, because no
comparison with it is ever true. The phone refuses it as a nozzle mismatch. It is not among the shared cases.

## Not covered

- A printer fed from lanes (the desktop's `afc_start_blocker`, with "changer not ready", "lane unknown", "lane
  empty", "file not checked" and "refused command"). The phone does not offer that printer yet.
- A nozzle written in hexadecimal in the file. The desktop reads its value; the phone reads 0 and so refuses.
