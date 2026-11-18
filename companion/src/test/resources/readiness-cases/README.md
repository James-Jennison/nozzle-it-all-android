# Readiness cases shared with NIA Desktop

These files say when a Snapmaker U1 may be sent a start for a file, and what a prepared G-code file says about
itself. The phone (`jobs/Readiness.kt`) and NIA Desktop (`read_gcode_facts()` and `start_blocker()` in
`src/slic3r/Utils/U1JobJournal.cpp`) must give the same answers.

| File | Cases | What each case holds |
|---|---|---|
| `u1-start.json` | 47 | the file's facts, the printer's status as Moonraker reports it, the filament-to-toolhead map, whether a start is asked, and the refusal expected (`kind` uses the desktop's names) |
| `gcode-facts.json` | 16 | a file's text, and the model, nozzles and commands read from it |

`source` in each case is `desktop test` when it was taken from the desktop's own tests
(`tests/slic3rutils/test_u1_job_journal.cpp`), `added for the phone`, or `added after review`.

## How they were checked against the desktop

On 18 November 2026 the two desktop functions were copied unchanged from the desktop's source (commit `098d83432f`)
into a small program, compiled on GTHost against Boost 1.84 and the desktop's own JSON library, and run on every
case here: 63 cases, none differed. The program never sets a locale, so it ran in the plain "C" one; the phone's
code assumes that locale for letter case, blanks and numbers. The program is kept with the reports, in
`report/companion/readiness-check/`. The desktop's test suite does not read these files yet.

Only the refusal (kind, detail, filament, toolhead, the two nozzles) is held to the desktop here. The sentences
shown to the person were copied from the desktop's `U1LanPrintHost.cpp` by hand and are not checked by these files.

## Where the phone differs, on purpose

Both make the phone refuse more, never less.

- A sliced nozzle written as `nan` in the file: the desktop reads it and lets the start through, because no
  comparison with it is ever true. The phone refuses it as a nozzle mismatch. It is not among the shared cases,
  since JSON cannot write such a number.
- The printer's answer as text: the phone reads it only when it is JSON as the standard writes it
  (`parseStandardJson`). Android's own reader takes single quotes, comments and `NaN`; the desktop's does not, and
  an answer the desktop cannot read is "no usable status".

## Not the same on both sides, and not covered

- A printer fed from lanes (the desktop's `afc_start_blocker`, with "changer not ready", "lane unknown", "lane
  empty", "file not checked" and "refused command"). The phone does not offer that printer yet.
- Bytes in a file that are not valid UTF-8: the desktop keeps them as they are, the phone shows a replacement mark
  in the model name and in the commands. No rule ported so far compares commands; the lane rules will, and must
  then compare bytes.
- The phone reads the whole file into memory. A limit, or reading line by line, comes with the sender.
