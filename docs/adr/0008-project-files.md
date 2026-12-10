# 0008. Project files: saved by the person, imported on Home

- Status: Accepted
- Date: 2026-12-10
- Issues: #339
- Builds on: [0002](0002-project-format.md). Clipra Desktop's ADR 0003 reads and writes the same format.

## Context
Clipra Desktop imports a phone's `project.json` and relinks its media by fingerprint (its ADR 0003, point 6). The phone could not hand that file out or take one in:
- the document lives in the app's private files (0002);
- backups and device-to-device transfers are off (`AndroidManifest.xml`), so nothing copies it off the device;
- the only intent filter is the launcher, and Home had no import.

The product rule says media, transcripts and edits never leave the device. The triage asked the owner whether the phone may hand the file to the person and take one in (#339). On 2026-12-10 the owner had #339 built, and it follows the triage's recommended reading: a project file the person saves on purpose is their own act, as a saved export is. Clipra keeps the file on the device; the person moves it. A share sheet was the other option and is left out.

## Decision
- **Out: Save project file**, in a project's menu on Home.
  - It writes the document Clipra keeps (`ProjectJson`, unchanged) to Download/Clipra as `<project-name>.clipra.json`, next to where the `.otio` export extra goes.
  - Only the `project.json` goes. Imported LUTs, voiceover recordings and saved text templates live outside it, on the phone and on the desktop, so a moved project loses them. Media files never go with it.
  - There is no share sheet: Clipra hands the file to no other app. The file stays in Download/Clipra until the person moves it (a cable, a file manager).
- **In: Import project**, beside Recent on Home.
  - The system file picker opens it (`OpenDocument`; no storage permission). A file over 32 MB is not read.
  - The project gets a new id, so the same file imported twice gives two projects. Everything else is kept.
  - The editor opens on the Missing media sheet when media is missing. A desktop project links its media by `file://` URIs of the desktop's paths, so it all shows as missing. Find file relinks each one: a file with the same fingerprint only changes the link (`RelinkMedia`). The phone and the desktop compute the same fingerprint (`MediaInspectorTest.theFingerprintIsTheDesktops`).
  - A file Clipra can't read is not imported, and Home says "Couldn't read that file". A project from a newer Clipra is refused with its own message (0002).
- **An imported document is untrusted input.**
  - Media ids and clip ids name files in the caches, so they must be plain names (letters, digits, `-`, `_`, `.`, not starting with a dot). Otherwise the file is refused.
  - An imported project owns no voiceover recording (`recorded` is cleared), so deleting it never deletes a file.
- **Desktop-only fields.** The phone keeps every field it knows. Fields only the desktop or a newer Clipra writes are dropped when the phone imports the file, as the desktop's ADR 0003 (point 4) expects. On 2026-12-10 there were none: the desktop's `enterUs` and `exitUs` are kept since #332.
- **Not in this decision:** opening a project file from another app (an intent filter, next to #338's share target), and bundling media or the extras with the project.

## Consequences
- The route the desktop documents works in both directions. `ProjectRepositoryTest` imports a file written by the desktop's own encoder (`desktop-night-tram.json`) and relinks its media by fingerprint.
- `spec.md` and `CLAUDE.md` name the saved project file beside the exports under "On-device only". The manifest keeps backups and device-to-device transfers off.
- A format change that the desktop doesn't know yet makes the desktop refuse the phone's newer file, and the other way round. Each app's reader catches up in its own repository (desktop ADR 0003, point 5).
- The project file carries the words of text clips, captions and transcripts. Once saved, it is the person's file, like an export with burned-in captions.
