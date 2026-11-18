# Job-record fixtures shared by NIA Desktop and the companion

Rule R3 of the start-safety contract: both sides keep the same record. These files are what "the same" is checked against.

- `desktop-written/`: records NIA Desktop itself wrote during its acceptance runs, copied unchanged. The companion must read
  each one and write back the same content, key for key.
- `derived/`: states a record only passes through, so no finished run leaves one behind. Made by hand from
  `desktop-written/printing.json`, following the desktop's `to_json` in `U1JobJournal.cpp`.
- `untrustworthy/`: records neither side may trust (rule R2). Each must be listed as unreadable, never repaired.

The desktop does not run these files yet; that is owed, and until then the desktop's own unit tests are its side of the check.
