# Readiness cases shared with NIA Desktop

These files say when a Snapmaker U1 may be sent a start for a file, and what a prepared G-code file says about
itself. The phone (`jobs/Readiness.kt`) and NIA Desktop (`read_gcode_facts()` and `start_blocker()` in
`src/slic3r/Utils/U1JobJournal.cpp`) must give the same answers.

| File | Cases | What each case holds |
|---|---|---|
| `u1-start.json` | 50 | the file's facts, the printer's status as Moonraker reports it, the filament-to-toolhead map, whether a start is asked, and the refusal expected (`kind` uses the desktop's names) |
| `gcode-facts.json` | 20 | a file's text, and the model, nozzles and commands read from it; `nozzles_plain` where it is held |

`source` in each case is `desktop test` when it was taken from the desktop's own tests
(`tests/slic3rutils/test_u1_job_journal.cpp`), `added for the phone`, `added after review`, or `added when the desktop
took the phone's nozzle rule`.

## How they were checked against the desktop

On 18 November 2026 the two desktop functions were copied unchanged from the desktop's source (commit `098d83432f`)
into a small program, compiled on GTHost against Boost 1.84 and the desktop's own JSON library, and run on every
case here: 63 cases, none differed. The program never sets a locale, so it ran in the plain "C" one; the phone's
code assumes that locale for letter case, blanks and numbers. The program is kept with the reports, in
`report/companion/readiness-check/`. Since 20 November 2026 the desktop's own test suite reads these files too
("The readiness cases shared with the companion get the answers they name").

Only the refusal (kind, detail, filament, toolhead, the two nozzles) is held to the desktop here. The sentences
shown to the person were copied from the desktop's `U1LanPrintHost.cpp` by hand and are not checked by these files.

## Where the phone differs, on purpose

Both make the phone refuse more, never less. (A nozzle line that is not plain numbers was one of them until
16 December 2026; both now refuse to start such a file, `FileNotChecked`, detail `nozzle_diameter`.)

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
