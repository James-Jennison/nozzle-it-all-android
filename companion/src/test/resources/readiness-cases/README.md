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

- A nozzle line that holds anything but plain numbers (`0x1p-2`, `0.4mm`, `abc`, `nan`, an empty place, a number
  too large or too small to hold): the desktop reads what it can, by the system's own number reader, which is
  not one program across Linux, Windows and macOS (only Linux was run here). Left out values shift the list, so a filament can end up compared with another filament's
  nozzle. The phone still reads the list as the desktop on Linux does (the shared cases hold that), but it does not
  start such a file: `FileNotChecked`, detail `nozzle_diameter`. Shown by running the desktop's code: for
  `0x1p-1070,0.4` Linux reads two nozzles where a reading that drops the first gives one.
- The printer's answer as text: the phone reads it only when it is JSON as the standard writes it
  (`parseStandardJson`). Android's own reader takes single quotes, comments and `NaN`; the desktop's does not, and
  an answer the desktop cannot read is "no usable status".
  Checked by running the desktop's own JSON library: it does not read `{"a":1e999}` ("number overflow"), and for a
  name written twice it keeps the last, as Android's reader does (tried on the Razr; the unit tests' reader
  refuses such a document, so that one is an on-phone test).
- An answer nested more than 128 deep: the desktop would read it, the phone does not. No printer answers so.

## Not the same on both sides, and not covered

- A printer fed from lanes (the desktop's `afc_start_blocker`, with "changer not ready", "lane unknown", "lane
  empty", "file not checked" and "refused command"). The phone does not offer that printer yet.
- Bytes in a file that are not valid UTF-8: the desktop keeps them as they are, the phone shows a replacement mark
  in the model name and in the commands. No rule ported so far compares commands; the lane rules will, and must
  then compare bytes.
- The phone reads the whole file into memory. A limit, or reading line by line, comes with the sender.
