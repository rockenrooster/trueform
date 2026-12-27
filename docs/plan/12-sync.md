# M12 — Music sync with the PC

Proposal of 2026-11-30, updated the same day with the owner's answers (section 12). S1 to S3 are built and checked on
the emulator (`docs/PROGRESS.md`, M12); S4, the move off Syncthing, needs the owner.
Screens: `docs/design/sync-mockup.html`. Read with `cloudform-plan.md`, `docs/architecture.md` and `docs/api.md` in
the Cloudform repository: most of the PC side already exists there.

## 1. What the owner asked for

- The master copy of the music stays on the PC, in one or more music folders set up on the PC.
- Each phone syncs all of them or chosen ones, down to single folders, and stays in step with the PC.
- Music added to or deleted from a phone changes the PC only after an explicit confirmation.
- One phone today; more phones, family accounts included, can be added.
- Only music files and their artwork sync.
- Syncthing leaves the stack. Today it sends the music from the PC (Send Only) to the phone (Receive Only).
  Cloudform replaces it for photos (its plan switches Syncthing off on 2027-02-07); music is the last thing it does.

## 2. Behaviour

The PC to phone direction is automatic. The phone to PC direction always asks.

| Change | What happens |
|---|---|
| Added, changed, renamed or moved on the PC | Copied to the phone by itself. Moves and renames are renames on the phone: nothing downloads again, play counts and playlists follow. |
| Deleted on the PC | Removed from the phone by itself. More than 50 removals in one run (setting) asks first, with the list. |
| Added on the phone, inside a synced folder | Waits in Review: **Send to PC** or **Keep on phone only**. |
| Deleted on the phone by another app or a file manager | Waits in Review: **Put back**, **Keep off this phone** (stays on the PC, stops syncing) or **Delete on PC too** (to Cloudform's Trash, 30 days). |
| Changed on the phone (another app edited the tags) | Waits in Review: **Send to PC** (the PC's copy goes to the Trash) or **Use the PC's copy**. |
| Deleted inside TrueForm (song, folder or selection menu) | Asked on the spot: **Remove from this phone** (stays on the PC, stops syncing) or **Delete from phone and PC**. |
| A folder or library unticked in Folders to sync | Its copies leave the phone after one confirmation that names the size; the PC keeps everything. |

- A file waiting in Review is frozen: a change on the PC does not overwrite it until the owner decides.
- A file here that the PC already holds (same SHA-256) is never a decision.
- **What syncs:** audio files (the scanner's extension list, `03-library-scanner.md` T3) and artwork: `jpg`, `jpeg`,
  `png` and `webp` images in a folder that holds audio (cover, folder and front images, whatever their names).
  Image-only folders such as `Scans` don't sync. Every other file is invisible to sync on both sides: never sent,
  never removed, never reported (lyrics, playlists, cue sheets, `.nomedia`).
- **Who may delete on the PC:** a phone of an admin account, any music file; the phones of other accounts, only
  files their own phones sent (Cloudform's rule for photos). Where it isn't allowed, TrueForm doesn't offer it.

## 3. Where the server lives: an optional part of Cloudform

Music sync is an optional part of Cloudform's service: **Settings → Music sync**, off by default. Off, nothing is
indexed and the music routes answer `404 music_sync_off`, so Cloudform users without TrueForm never see it. On, it
reuses what Cloudform already has: the Windows service and tray icon, QR pairing, device tokens and revoking, the
home and away addresses and HTTPS, the folder watcher and nightly rescan, Range downloads, chunked resumable uploads
with a hash-checked commit that never overwrites, the Trash with Undo, alerts, the health page (drive missing, disk
full) and signed self-updates. Its code is a module of its own (`cf-server/src/music.rs` and its routes), beside
the photo code rather than inside it.

Set aside: a separate "TrueForm Sync" service (rebuilds the list above, and is one more thing to install, update and
watch) and reading a Windows share over SMB (home network only, a Windows password on the phone, no change feed, no
Trash).

Cloudform's `/api/v1/info` announces `music_sync: 1` while it is on, so an older or switched-off PC gets a clear
message on the phone instead of errors.

## 4. How it fits together

```
PC: Cloudform service, Music sync on                 Phone: TrueForm
Music libraries set up on the PC,                      one phone folder per chosen library,
  e.g. D:\Music and E:\Hi-Res                          each also one of TrueForm's music folders
  watcher + nightly rescan
  music index (audio and artwork only):              SyncJob (JobScheduler): Wi-Fi, every 2 h,
  library, path, size, mtime, SHA-256, seq             app start, "Sync now"

  GET  /music/folders ──── folder sizes ───────────►  Folders to sync: everything, or chosen libraries
  GET  /music/changes ──── index changes ──────────►    and folders
  GET  /music/file    ──── bytes, Range ───────────►  SyncPlanner → SyncEngine → scanner.request()
  POST /music/uploads ◄─── confirmed adds ──────────  Review: decisions on phone-side changes
  POST /music/delete  ◄─── confirmed deletes ───────
    → Trash (30 days) + an alert on the PC
```

## 5. Cloudform (server and web app): what is new

1. **Settings → Music sync:** the switch, the music libraries (each one any folder on the PC; added, renamed and
   removed there) and the TrueForm phones with their state.
2. **Library kind `music`.** Added from Settings → Music sync, or from Settings → Libraries with the kind set to
   Music. Music libraries never show in Photos, Albums, the timeline or search. Who sees which: admins, and the
   accounts ticked for it under Settings → Music sync (music libraries can't be in groups, and their ticks stay off
   the Users page). A music library must be writable to receive music from phones.
3. **Music index** in the cache database, for syncable files only (section 2): library, path, size, mtime, SHA-256,
   a change sequence number, and tombstones for deleted paths. Images count only while their folder holds audio; a
   folder that gains its first or loses its last audio file updates its images' entries. Hashes are computed once per
   file in the background and carried over on renames by the existing identity rules (file ids, or size and mtime on
   drive pools). A file is read again when its size, mtime or NTFS ChangeTime changes: tag editors that keep the
   file's date (and fit the edit into the tag's padding) change only the ChangeTime (2026-12-10). The old hash stays
   published until the new one is known; a re-read that finds the hash, size and mtime unchanged spends no sequence
   number. "Read again" on Cloudform's Music sync page re-reads every file of a library the same way. A file enters the change feed once it is hashed, so every entry has a hash; the first indexing shows
   its progress on the health page and on the phone. A cache rebuild changes `cache_id`: phones start over and
   re-adopt by hash, nothing downloads again.
   - SHA-256 rather than Cloudform's BLAKE3: Android has SHA-256 built in and hardware-accelerated; BLAKE3 would need
     a library in TrueForm.
4. **Device scope `music`.** Settings → Music sync → Pair a phone shows the QR code for TrueForm; it holds
   `trueform://pair?server=…&code=…`. Devices lists TrueForm phones as "Syncs music only". A TrueForm device may call
   only `/music/*`, `/device/me` and `/trash*` (Undo restores its deletes), and is revoked like any device. Any
   account can pair its phones; each phone sees its account's music libraries.
5. **Routes** (device token, scope `music`):

| Method | Path | Body → Response |
|---|---|---|
| GET | `/api/v1/music/libraries` | → the music libraries the account sees: id, name, online, writable, files, bytes, indexing progress |
| GET | `/api/v1/music/folders?library=` | → `[{dir, files, bytes}]`: every folder's own syncable files (the phone adds up subtrees for Folders to sync) |
| GET | `/api/v1/music/changes?library=&cache_id=&since=&limit=` | → `{cache_id, reset, cursor, entries: [{path, size, mtime, sha256, deleted, deletable}], more}`, limit ≤ 5000; asked only for libraries with something chosen. `deletable`: this account may delete or replace the file on the PC (section 2), so TrueForm offers it only there |
| GET | `/api/v1/music/file?library=&path=` | → the bytes; Range and `If-Range` (ETag = SHA-256) |
| POST | `/api/v1/music/uploads` | `{library, path, size, sha256, replaces?}` → `UploadState`; then the backup routes' chunk PUT and commit. Lands at that path and never over a file (`409 exists` with the PC file's SHA-256), unless `replaces` names the SHA-256 of the PC copy being replaced: that copy goes to the Trash first, so the delete rule applies (403 otherwise). The file is recorded as this account's. |
| POST | `/api/v1/music/delete` | `{library, items: [{path, sha256}], dry_run}` → `{trashed: [{path, trash_id}], refused: [{path, reason}]}`. At most 200 per call, to the Trash, only what this account may delete (section 2), and only while the PC file's SHA-256 still equals the phone's: a file edited on the PC since is refused. |
| PUT | `/api/v1/music/status` | `{files, bytes, waiting, decisions, last_sync}` → 204, shown under Settings → Music sync |

   Errors: `404 music_sync_off`; `503 library_offline` pauses that library only (drive missing: the existing marker
   check); `507 disk_full` (uploads only).
6. **Web app:** the switch and its page (music folders, who may sync each, phones, pairing); an alert per delete batch from a phone
   ("<phone> moved 5 songs to the Trash: Velvet Motor / Paper Lanterns. Restore within 30 days."). Music deletes list
   and restore in the existing Trash page.
7. **Tests:** `scripts/e2e-music.sh`, a script of its own beside `e2e-smoke.sh` (curl against `cloudform serve`):
   switched off → 404; two libraries and their folder sizes; a Range download; an upload; a refused overwrite; a
   delete to the Trash and its restore; refused deletes and replaces by another account and after an edit on the PC;
   the feed's `deletable` per account; an image-only folder not indexed; 503 for a library whose drive marker is gone
   while the other library still answers.

## 6. TrueForm (phone): what is new

Package `sync/` (`SyncApi`, `SyncPlanner`, `SyncEngine`, `SyncJob`) and `ui/sync/`. `HttpURLConnection` (as in the
updater), `MessageDigest` SHA-256 and `JobScheduler`. The QR code is read in the app, as Cloudform's app does:
CameraX and ZXing's core, the only new dependencies (the plan first left it to the phone's camera app, but the owner
looked for the camera in TrueForm, and a camera app may not open a `trueform://` link). A `trueform://pair` link opened
by another app still lands on the pairing confirmation.

### 6.1 Data (`sync.db`, a database of its own)

Not in `library.db`: its `onUpgrade` dropped every table until version 2 (it migrates now), so sync got its own.

```
libraries(id PK, name, folder, cache_id, cursor)       chosen libraries and where each lands on the phone
remote(library, path, size, mtime, sha, deletable)     the PC's index of chosen libraries; key (library, path)
local(library, path, size, mtime, sha, phone_only)     what sync placed or adopted; phone_only: kept on this phone only
rules(path PK, included)                               "" everything, "<library id>" a library, "<library id>/<dir>"
                                                       a folder or file; the longest matching prefix wins
log(id, at, text)                                      Settings → Sync → Sync log (the last 500 lines)
```

Each chosen library lands in a phone folder of its own: `Internal storage/<library name>` by default (a library named
Music lands in `Music`), or any folder, on an SD card too, as long as no two libraries' folders overlap. At pairing, a
folder holding Syncthing's `.stfolder` marker is offered first. Each phone folder becomes one of TrueForm's music
folders. Changing it later renames the folder when it stays on the same storage, and copies from the PC again when it
moves to other storage.

Private preferences: the server's addresses. The device token is kept in no-backup storage (`noBackupFilesDir`),
since `allowBackup` is on.

### 6.2 A sync run

`SyncEngine.runSync()`, one at a time, safe to stop at any point. Libraries go one after another; an offline one is
skipped with its reason.

1. Fetch `/music/changes` since the library's cursor into `sync_remote` (all of it when `cache_id` changed or the
   library was just chosen).
2. Walk the library's phone folder (sizes and dates only; names starting with `.` skipped; syncable files only) and
   hand the walk, `sync_local`, `sync_remote` and `sync_rules` to `SyncPlanner.plan()`, a pure function. It returns:
   - **download**: chosen, on the PC, missing or older here;
   - **adopt**: already here with the PC's path and size (Syncthing's copies): hashed on the phone, recorded as
     synced, not downloaded; a different hash becomes a "changed on this phone" decision;
   - **move**: a path gone from the PC whose SHA-256 reappears at a new path: renamed here, and TrueForm's track row
     is updated first, so play counts, playlists and waveforms follow even when the file name changed;
   - **remove**: gone from the PC, or no longer chosen, and unchanged here;
   - **decide**: added, deleted or changed here (section 2), listed in Review, nothing done;
   - **ask**: more removals than the setting allows (a library removed on the PC included), held for one question.
3. Apply. Downloads go to `<phone folder>/.trueform/tmp/` (same volume, `.nomedia`, invisible to the scanner),
   resume with Range, are checked for size and SHA-256, and are then renamed into place. Folders left empty are
   removed. Below 2 GB free on the phone, sync pauses with that reason.
4. `scanner.request()` at the end, and every 200 files on a long run so new albums show up while it works. The counts on
   the Sync page come from the plan just made when there was nothing to do, not from a second walk of the folder. A folder
   that can't be listed at the moment is left alone: its files are not taken for deleted (as in the scanner, 03 T3).
5. Report `PUT /music/status`.

A library added on the PC later shows up in Folders to sync. With "Everything on <PC>" ticked it syncs like the rest
(the free-space floor still applies); otherwise it waits, unticked.

### 6.3 Decisions

Review applies a choice at once. "Keep off this phone" and "Remove from this phone" add an exclusion to `sync_rules`
(the folder then shows as partly ticked). A file in a sync folder that was never synced (phone only) is simply deleted:
no exclusion, and no Undo, which could not bring it back. "Delete on PC too" and "Delete from phone and PC" first show what they
affect (songs, folders, size); their red button works only after a second, while a bar fills (Cloudform's rule
against quick taps); then a snackbar offers Undo for 10 seconds (restore from the Trash, files back on the phone).
Deletes go to the PC 200 files at a time, its limit for one request, and each answer is settled before the next goes out:
what the PC took leaves the phone even when a later request fails.
Send to PC uses Cloudform's chunked upload: 8 MiB chunks, resumable, the PC checks the hash before the file lands.

### 6.4 When it runs

- A periodic job, every 2 hours by default (setting: 15 minutes to a day), on an unmetered network unless "Use
  mobile data" is on, optionally only while charging.
- Whenever TrueForm comes to the front, not only when it starts from scratch: a check right away, at most one every
  2 minutes, on Wi-Fi (or mobile data when allowed); on mobile data otherwise, a job that waits for Wi-Fi.
- "Sync now": a user-initiated data-transfer job on Android 14 and later (no time limit, a progress notification).
  On older Android it is a normal job, which Android stops after about 10 minutes; the next run continues where it
  stopped (downloads resume).
- The OnePlus battery manager: right after pairing, TrueForm asks to run without battery restrictions (the casting
  prompt's request, with words for sync), unless it already does.

### 6.5 Permissions and network

- All files access (TrueForm already offers it): to replace and delete files other apps wrote, Syncthing's copies
  included.
- `RUN_USER_INITIATED_JOBS`, `RECEIVE_BOOT_COMPLETED` (the periodic job survives a restart); notifications exist.
- A `network_security_config` like Cloudform's app: plain HTTP allowed, because the PC's home address is plain HTTP
  until HTTPS through the reverse proxy is set up, and user-installed CAs trusted. On the home network the token and
  the music travel unencrypted, as with Cloudform's app today. Away from home only the HTTPS address works.
- Addresses: the paired address first, then the others the PC lists (`alt_urls`), as Cloudform's app does. Whatever
  answers there without being Cloudform (a hotspot's sign-in page, a proxy whose PC is off, a redirect) counts as no
  answer: its errors always carry a code and its answers are the JSON expected, so anything else means "not the PC at this
  address", the next one is asked, and the run ends as "Can't reach …" (`SyncApi.NotThePc`; `SyncApiTest`). Until
  2026-12-26 a page with status 200 closed the app at every start on such a network. Anything else that goes wrong in a
  run or a decision is a problem on the Sync page and a line in the log, never the end of the app.

## 7. Screens (`docs/design/sync-mockup.html`)

| Screen | What |
|---|---|
| Library top bar | A pill beside the update pill, only when there is something to see: "3 to review" (filled), "Sync paused" (outlined, warning colour). While copying, a line under the tabs like the scan line: "Syncing with HOME-PC · 34 of 120". In sync: nothing. |
| Pair with your PC | Settings → Sync. Two lines on what sync does, the steps on the PC, "Scan the code" (the camera inside the screen; it pairs as soon as it reads the code), "Paste a pairing link" for when the camera can't be used. Then: the PC's name to confirm, All files access, Folders to sync with what is already on the phone ticked, a phone folder for each chosen library. |
| Folders to sync | "Everything on <PC>" on top, then each music library (its PC folder, size and phone folder) with its folder tree: the music folder picker's tri-state boxes and rules, a size on every row, a bar of chosen size against the phone's free space. Save asks when files would leave the phone. |
| Sync | One status card (in sync, syncing, waiting and why, problem and the fix; per library where it differs), Sync now, the decisions waiting, counts (in sync, waiting, only on this phone, on the PC only), links to the settings. |
| Review changes | Grouped by kind (added, deleted, changed here), then by folder; the choices of section 2 per group; "All" per section. |
| Delete | In the song, folder and selection menus, for synced files: the two choices of section 2, the second only where this account may delete on the PC. Phone-only files: "Delete from this phone" alone. |

Settings, new category **Sync**: PC (paired with … / Pair), Folders to sync, Phone folders, Sync automatically,
Check every, Use mobile data, Only while charging, Ask before removing more than (files), Sync log, Unpair.

## 8. Moving off Syncthing

Today the PC sends (Send Only) and the phone receives (Receive Only): the phone holds what the PC sent, plus any
"local additions" Syncthing kept apart.

1. In Cloudform: turn on Music sync, add the music folder as a music library, let it finish indexing.
2. In Syncthing, on the phone and the PC: remove the music folder from the share without deleting files. Two
   syncers on one folder fight.
3. Pair TrueForm. The folder Syncthing used is offered first as the library's phone folder; what is already there
   comes ticked in Folders to sync.
4. The first run adopts: same path and size → hashed on the phone and kept. Expected: nothing downloads; local
   additions, if any, show in Review.
5. Remove Syncthing once photos (Cloudform) and music both run without it.

## 9. Work, in order

| Step | Repository | What | Done when |
|---|---|---|---|
| S1 | Cloudform | the switch, library kind, index (audio and artwork) with SHA-256 and change feed, `/music/*`, the `music` scope and TrueForm pairing, delete rights per account, web additions, e2e | the e2e cases of section 5.7 pass |
| S2 | TrueForm | pairing, tables, `SyncPlanner` with JVM tests, libraries and their phone folders, downloads, adoption, moves, removals, the job, Sync and Folders to sync screens | on the emulator against `cloudform.exe serve` on this PC (`10.0.2.2` from the emulator), two libraries: a 2,000-file tree syncs; PC adds, edits, renames and deletes arrive; a run killed mid-download resumes; Wi-Fi off waits; one library offline, the other syncs |
| S3 | TrueForm | Review, uploads, deletes to the PC with Undo, the Delete sheet, the removal question | every row of section 2 on the emulator, with an admin and a family account |
| S4 | both | the owner's library: section 8, counts compared with the PC, a week of daily use | Syncthing removed |

`SyncPlanner` gets the JVM tests (every row of section 2, what syncs, adopt, moves, frozen files, the removal limit,
rule prefixes across libraries): it is the one piece that must never be wrong, and it needs no phone.

The checks: `scripts/e2e-music.sh` in Cloudform (S1); `scripts/sync-emulator.sh <cloudform checkout> <serial>` here
(S2 and S3: the debug app driven by its `sync_*` debug commands against `cloudform.exe serve`).

## 10. Pitfalls

- Don't compare phone dates with PC dates: setting a file's date can fail on Android storage. `sync_local` keeps
  what the phone reports after writing.
- Android names are at most 255 bytes of UTF-8, NTFS names 255 UTF-16 characters: a long non-Latin name can't be
  created on the phone. It goes to the sync log as "name too long for Android" and is not retried every run.
- Android's shared storage ignores case: a rename on the PC that only changes case is done in two steps here.
- A cover image that sync adds or replaces: clear `art_hash` of the tracks in that folder, or the old picture stays
  in TrueForm's artwork cache.
- The release app and the `.debug` build on one phone must never sync one folder. Each phone folder holds
  `.trueform/owner` (the app's package), and another TrueForm refuses it while that app is installed. Tests use their
  own folders.
- A download resumed after the file changed on the PC: the hash check catches it, the copy is dropped and fetched
  whole on the next run, and what is left in `.trueform/tmp` after a full pass is deleted.
- A library renamed on the PC keeps its id: its phone folder stays where it is.

## 11. Not in this plan (later, if wanted)

- Smaller copies for the phone (FLAC to Opus on the PC; Cloudform bundles ffmpeg).
- Sending only the changed parts of an edited file: retagging 1,000 FLAC files on the PC downloads them again.
- Browsing or streaming PC-only music in TrueForm.
- Lyrics, playlists and cue sheets (the owner chose music and artwork only); such files on the phone are left alone.

## 12. Owner's answers (2026-11-30)

| Question | Answer |
|---|---|
| Where the server lives | An optional part of Cloudform's service |
| The library | Music folders are set up on the PC (several allowed); each phone syncs all of them or chosen ones |
| Syncthing today | The PC is Send Only, the phone Receive Only |
| Phones | One now; adding more must be possible |
| A Delete action inside TrueForm | Yes |
| What syncs | Music files and artwork only |
| The library (said during the work) | `D:\Music\Music`: 721 audio files, 9.0 GB, no images, 55 folders with music, on a DrivePool (CoveFS) pool; Syncthing's `.stfolder` at its root |

The design still holds at Cloudform's scale (up to 500,000 files and a few TB).
