#!/usr/bin/env bash
# Music sync end to end: the debug app on an emulator against a local Cloudform (docs/plan/12-sync.md section 9, S2-S3).
#   scripts/sync-emulator.sh <cloudform checkout> <emulator serial> [port]
# Needs: the emulator running (CLAUDE.md: Trueform_API35, headless, its own port), the debug APK installed, cloudform.exe
# built in the checkout (cargo build -p cf-server), Git Bash with curl and python. The app stays muted: nothing plays.
set -euo pipefail
CF="$(cd "$1" && pwd)"; SERIAL="$2"; PORT="${3:-8435}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WORK="$ROOT/captures/sync-e2e"
S="http://127.0.0.1:$PORT"
ADB="${LOCALAPPDATA//\\//}/Android/Sdk/platform-tools/adb.exe"
PKG=dev.trueform.player.debug
PHONE=/storage/emulated/0/Music
HIRES=/storage/emulated/0/Hi-Res   # where a second library lands by itself
J() { python -c "import sys,json; d=json.load(sys.stdin); $1"; }
pass() { echo "  ok  $*"; }
fail() { echo "FAIL  $*"; exit 1; }
sha() { python -c "import hashlib,sys; print(hashlib.sha256(open(sys.argv[1],'rb').read()).hexdigest())" "$1" | tr -d '\r'; }
abs() { python -c "import os,sys; print(os.path.abspath(sys.argv[1]).replace('\\\\','/'))" "$1" | tr -d '\r'; }
sh() { MSYS_NO_PATHCONV=1 "$ADB" -s "$SERIAL" shell "$@" | tr -d '\r'; }
# Git Bash would turn /storage/... into a Windows path: no conversion for adb, a Windows path for local files.
push() { MSYS_NO_PATHCONV=1 "$ADB" -s "$SERIAL" push "$(cygpath -w "$1")" "$2" >/dev/null; }
psha() { sh "sha256sum '$1' 2>/dev/null" | cut -d' ' -f1; }
# A debug command; prints the app's answer (the sync state as JSON).
# The phone's shell reads the line again: every argument goes in single quotes (links hold &, rules JSON holds quotes).
cmd() { local c="$1"; shift; local a=(); for x in "$@"; do a+=("'${x//\'/\'\\\'\'}'"); done
  MSYS_NO_PATHCONV=1 "$ADB" -s "$SERIAL" shell am broadcast -n "$PKG/dev.trueform.player.DebugReceiver" -a tf.CMD --es cmd "$c" "${a[@]}" \
  | tr -d '\r' | sed -n 's/.*data="\(.*\)"$/\1/p'; }
state() { cmd sync_state; }
# Waits up to $1 seconds (90) for the run going on to end; prints the state.
idle() { for _ in $(seq 1 "${1:-90}"); do [[ $(state | J "print(int(d['running']))") == 0 ]] && break; sleep 1; done; state; }
run_sync() { cmd sync_run >/dev/null; sleep 2; idle "${1:-90}"; }
# Waits until the PC has checksummed everything (watcher, then checksums).
indexed() { sleep 5; for _ in $(seq 1 60); do curl -sf "${C[@]}" "$S/api/v1/admin/music" | J "assert all(l['indexing']==0 for l in d['libraries'])" 2>/dev/null && return; sleep 1; done; fail "the PC's index"; }
pcount() { sh "find '$1' -type f 2>/dev/null | wc -l"; }

rm -rf "$WORK"; mkdir -p "$WORK"
M="$WORK/lib/Music"
CORPUS="$ROOT/app/src/androidTest/assets/media"
mkdir -p "$M/Northern Static/Glass Harbor" "$M/Velvet Motor/Paper Lanterns" "$WORK/lib/Photos"
F1=$(ls "$CORPUS"/*.flac | head -1); F2=$(ls "$CORPUS"/*.mp3 | head -1); F3=$(ls "$CORPUS"/*.ogg | head -1)
cp "$F1" "$M/Northern Static/Glass Harbor/01 First Light.flac"
cp "$F2" "$M/Northern Static/Glass Harbor/02 Low Tide.mp3"
cp "$F3" "$M/Velvet Motor/Paper Lanterns/01 Signal Fires.ogg"
python -c "import os,sys; open(sys.argv[1],'wb').write(os.urandom(4000))" "$M/Northern Static/Glass Harbor/cover.jpg"
python -c "import sys; open(sys.argv[1],'wb').write(b'not music')" "$M/Velvet Motor/notes.txt"

"$CF/target/debug/cloudform.exe" serve --data-dir "$WORK/data" --listen "127.0.0.1:$PORT" >"$WORK/server.log" 2>&1 &
SERVER=$!
trap 'kill $SERVER 2>/dev/null || true' EXIT
for _ in $(seq 1 30); do curl -sf "$S/health" >/dev/null && break; sleep 0.5; done
C=(-b "$WORK/cookies.txt" -c "$WORK/cookies.txt" -H "x-cloudform: 1")
JSON=(-H "content-type: application/json")
curl -sf "${C[@]}" "${JSON[@]}" -X POST "$S/api/v1/setup" \
  -d "{\"username\":\"owner\",\"display_name\":\"Owner\",\"password\":\"correct horse battery\",\"libraries\":[{\"name\":\"Photos\",\"path\":\"$(abs "$WORK/lib/Photos")\",\"writable\":true}]}" >/dev/null
SECRET=$(curl -sf "${C[@]}" "${JSON[@]}" -X POST "$S/api/v1/account/totp/begin" -d '{}' | J "print(d['secret'])" | tr -d '\r')
read -r _ CODE < <(python "$CF/scripts/totp.py" "$SECRET" -1 | tr -d '\r')
curl -sf "${C[@]}" "${JSON[@]}" -X POST "$S/api/v1/account/totp/confirm" -d "{\"code\":\"$CODE\"}" >/dev/null
curl -sf "${C[@]}" "$S/api/v1/admin/settings" | J "d['music_sync']=True; print(json.dumps(d))" >"$WORK/settings.json"
curl -sf "${C[@]}" "${JSON[@]}" -X PUT "$S/api/v1/admin/settings" --data-binary "@$WORK/settings.json" >/dev/null
MID=$(curl -sf "${C[@]}" "${JSON[@]}" -X POST "$S/api/v1/admin/libraries" -d "{\"name\":\"Music\",\"path\":\"$(abs "$M")\",\"writable\":true,\"music\":true}" | J "print(d['id'])" | tr -d '\r')
for _ in $(seq 1 40); do curl -sf "${C[@]}" "$S/api/v1/admin/music" | J "assert d['libraries'][0]['files']==4 and d['libraries'][0]['indexing']==0" 2>/dev/null && break; sleep 0.5; done
LINK=$(curl -sf "${C[@]}" -X POST "$S/api/v1/devices/pair-code?app=trueform" | J "print(d['pair_url'])" | tr -d '\r')
LINK="${LINK//127.0.0.1/10.0.2.2}"   # the emulator reaches the PC there
pass "Cloudform: music sync on, 4 files indexed, pairing code ready"

# The phone as Syncthing left it: one file the same, one changed, one only here; the app muted, its music folder set.
sh "rm -rf '$PHONE' '$HIRES'; mkdir -p '$PHONE/Northern Static/Glass Harbor' '$PHONE/Bandcamp/Night Drive'"
push "$M/Northern Static/Glass Harbor/01 First Light.flac" "$PHONE/Northern Static/Glass Harbor/01 First Light.flac"
python -c "import sys; b=open(sys.argv[1],'rb').read(); open(sys.argv[2],'wb').write(b[:-16]+b'X'*16)" "$M/Northern Static/Glass Harbor/02 Low Tide.mp3" "$WORK/changed.mp3"
push "$WORK/changed.mp3" "$PHONE/Northern Static/Glass Harbor/02 Low Tide.mp3"
push "$F1" "$PHONE/Bandcamp/Night Drive/01 Night.flac"
# claimed once by the release app, which isn't installed here: the debug build takes the folder over
[[ -z $(sh "pm path dev.trueform.player") ]] || fail "the release app must not be on the test emulator"
sh "mkdir -p '$PHONE/.trueform' && echo dev.trueform.player > '$PHONE/.trueform/owner' && mkdir '$PHONE/.stfolder'"
sh "pm grant $PKG android.permission.READ_MEDIA_AUDIO; appops set $PKG MANAGE_EXTERNAL_STORAGE allow; am force-stop $PKG"
cmd mute >/dev/null; cmd roots --es paths "$PHONE" >/dev/null
pass "phone seeded like Syncthing left it"

cmd sync_pair --es link "$LINK" | J "assert d['paired'], d" || fail "pairing"
# Folders to sync, first opened: Syncthing's folder, with the PC folders already in it ticked; only the cover to copy.
G="$M/Northern Static/Glass Harbor"
cmd sync_here | J "assert d['rules']=={'$MID/Northern Static':True} and d['folders']=={'$MID':'$PHONE'}, d; \
assert d['chosen']==$(python -c "import os,sys; print(sum(map(os.path.getsize, sys.argv[1:])))" "$G"/*.*) and d['toCopy']==$(stat -c %s "$G/cover.jpg"), d" \
  || fail "what's already here comes ticked"
cmd sync_rules --es json '{"":true}' --es folder "$PHONE" | J "assert d['libraries']==1, d" || fail "choose everything"
pass "paired, everything chosen"

OUT=$(run_sync)
echo "$OUT" | J "assert not d['problem'], d; assert d['synced']==3, d; assert sorted(d['decisions'])==['ADDED Music/Bandcamp/Night Drive/01 Night.flac','CHANGED Music/Northern Static/Glass Harbor/02 Low Tide.mp3'], d" \
  || fail "first run: $OUT"
[[ $(psha "$PHONE/Velvet Motor/Paper Lanterns/01 Signal Fires.ogg") == $(sha "$M/Velvet Motor/Paper Lanterns/01 Signal Fires.ogg") ]] || fail "download"
[[ $(psha "$PHONE/Northern Static/Glass Harbor/cover.jpg") == $(sha "$M/Northern Static/Glass Harbor/cover.jpg") ]] || fail "artwork"
[[ -z $(sh "ls '$PHONE/Velvet Motor/notes.txt' 2>/dev/null") ]] || fail "only music and artwork"
[[ $(psha "$PHONE/Northern Static/Glass Harbor/02 Low Tide.mp3") == $(sha "$WORK/changed.mp3") ]] || fail "a changed copy must not be overwritten"
[[ $(sh "cat '$PHONE/.trueform/owner'") == "$PKG" ]] || fail "the folder names the app that syncs it"
pass "first run: 1 adopted, 2 copied, the changed copy and the phone-only album wait for a decision"

cmd sync_decide --es kind ADDED --es action send >/dev/null
[[ $(sha "$M/Bandcamp/Night Drive/01 Night.flac") == $(sha "$F1") ]] || fail "send to PC"
cmd sync_decide --es kind CHANGED --es action usepc >/dev/null
[[ $(psha "$PHONE/Northern Static/Glass Harbor/02 Low Tide.mp3") == $(sha "$M/Northern Static/Glass Harbor/02 Low Tide.mp3") ]] || fail "use the PC's copy"
state | J "assert d['decisions']==[] and d['synced']==5, d" || fail "decisions settled"
pass "decisions: sent to the PC, the PC's copy used"

# The PC changes: a new album, a rename, a delete.
mkdir -p "$M/Slow Comet/First"; cp "$F2" "$M/Slow Comet/First/01 Arrival.mp3"
mv "$M/Velvet Motor/Paper Lanterns" "$M/Velvet Motor/Paper Lanterns (Remaster)"
rm "$M/Northern Static/Glass Harbor/cover.jpg"
sleep 6   # the PC's watcher and checksums
OUT=$(run_sync)
echo "$OUT" | J "assert not d['problem'] and d['decisions']==[], d" || fail "second run: $OUT"
[[ -n $(sh "ls '$PHONE/Slow Comet/First/01 Arrival.mp3'") ]] || fail "new album"
[[ -n $(sh "ls '$PHONE/Velvet Motor/Paper Lanterns (Remaster)/01 Signal Fires.ogg'") ]] || fail "renamed folder"
[[ -z $(sh "ls '$PHONE/Velvet Motor/Paper Lanterns' 2>/dev/null") ]] || fail "old folder gone"
[[ -z $(sh "ls '$PHONE/Northern Static/Glass Harbor/cover.jpg' 2>/dev/null") ]] || fail "deleted on the PC"
# one copied (the new album): the renamed folder moved here instead of downloading again
echo "$OUT" | J "assert any(l.endswith('1 copied from the PC') for l in d['log'][:6]), d['log']" || fail "a rename must not download again"
pass "PC changes arrive: new album, a rename (moved here), a delete"

# Deleted on the phone by another app: a decision; delete on the PC too.
sh "rm '$PHONE/Slow Comet/First/01 Arrival.mp3'"
state | J "assert d['decisions']==['DELETED Music/Slow Comet/First/01 Arrival.mp3'], d" || fail "phone delete noticed"
cmd sync_decide --es kind DELETED --es action deletepc >/dev/null
[[ ! -f "$M/Slow Comet/First/01 Arrival.mp3" ]] || fail "delete on the PC too"
curl -sf "${C[@]}" "$S/api/v1/trash" | J "assert any(t['original_path']=='Slow Comet/First/01 Arrival.mp3' for t in d), d" || fail "in the PC's Trash"
pass "deleted here, then on the PC: in its Trash"
cmd sync_undo >/dev/null
[[ -f "$M/Slow Comet/First/01 Arrival.mp3" ]] || fail "Undo puts it back on the PC"
OUT=$(run_sync)
[[ $(psha "$PHONE/Slow Comet/First/01 Arrival.mp3") == $(sha "$M/Slow Comet/First/01 Arrival.mp3") ]] || fail "and back on the phone at the next run: $OUT"
pass "Undo: back on the PC, and on the phone at the next run"

# TrueForm's Delete: remove from this phone only; it stays on the PC and doesn't come back.
cmd sync_delete --es path "$PHONE/Northern Static/Glass Harbor/01 First Light.flac" --ez pc false >/dev/null
[[ -z $(sh "ls '$PHONE/Northern Static/Glass Harbor/01 First Light.flac' 2>/dev/null") ]] || fail "removed here"
OUT=$(run_sync)
[[ -z $(sh "ls '$PHONE/Northern Static/Glass Harbor/01 First Light.flac' 2>/dev/null") ]] || fail "it must not come back: $OUT"
[[ -f "$M/Northern Static/Glass Harbor/01 First Light.flac" ]] || fail "stays on the PC"
pass "Delete: removed from this phone only, stays off"

# More removals than the limit: one question first.
cmd set --es key sync_ask_over --es value 10 >/dev/null
mkdir -p "$M/Bulk"; for n in $(seq 1 12); do cp "$F3" "$M/Bulk/$n.ogg"; done
sleep 6; OUT=$(run_sync); echo "$OUT" | J "assert d['askRemove']==0, d" || fail "bulk copied: $OUT"
[[ $(sh "ls '$PHONE/Bulk' | wc -l") == 12 ]] || fail "12 copied"
rm -rf "$M/Bulk"; sleep 6
OUT=$(run_sync); echo "$OUT" | J "assert d['askRemove']==12, d" || fail "ask before removing 12: $OUT"
[[ $(sh "ls '$PHONE/Bulk' | wc -l") == 12 ]] || fail "nothing removed before the OK"
cmd sync_approve >/dev/null; sleep 3
for _ in $(seq 1 30); do [[ $(state | J "print(int(d['running']))") == 0 ]] && break; sleep 1; done
[[ -z $(sh "ls '$PHONE/Bulk' 2>/dev/null") ]] || fail "removed after the OK"
pass "12 removals by the PC waited for one OK"

# Edited on the PC (its tags, say): the phone's copy is replaced.
V="Velvet Motor/Paper Lanterns (Remaster)/01 Signal Fires.ogg"
python -c "import sys; open(sys.argv[1],'ab').write(b'\0'*64)" "$M/$V"
indexed; OUT=$(run_sync)
[[ $(psha "$PHONE/$V") == $(sha "$M/$V") ]] || fail "an edit on the PC: $OUT"
pass "an edit on the PC arrives"

# Edited on the PC with the file's size and date kept (a tag editor that keeps the date, the new title in the tag's
# padding): the PC notices by the file's ChangeTime, the phone's copy is replaced and TrueForm reads its tags again.
D="Drafts/01 Draft.mp3"; mkdir -p "$M/Drafts"
python -c "
import sys
t=b'\x00Draft take'; fr=b'TIT2'+len(t).to_bytes(4,'big')+b'\x00\x00'+t; body=fr+b'\x00'*512; n=len(body)
open(sys.argv[2],'wb').write(b'ID3\x03\x00\x00'+bytes([(n>>21)&127,(n>>14)&127,(n>>7)&127,n&127])+body+open(sys.argv[1],'rb').read())
" "$CORPUS/gap_a.mp3" "$M/$D"
# TrueForm's title for the copy, waited for (the scan after a run is debounced, then reads tags)
title() { local t=""; for _ in $(seq 1 30); do t=$(cmd track --es path "$PHONE/$D" | J "print(d['title'])" | tr -d '\r')
  [[ $t == "$1" ]] && return; sleep 1; done; fail "TrueForm's title for $D: '$t', not '$1'"; }
indexed; run_sync >/dev/null
title "Draft take"
python -c "
import os,sys
p=sys.argv[1]; st=os.stat(p); b=open(p,'rb').read(); assert b.count(b'Draft take')==1
open(p,'r+b').write(b.replace(b'Draft take',b'Final take')); os.utime(p, ns=(st.st_atime_ns, st.st_mtime_ns))
" "$M/$D"
for _ in $(seq 1 15); do sleep 2; OUT=$(run_sync); [[ $(psha "$PHONE/$D") == $(sha "$M/$D") ]] && break; done
[[ $(psha "$PHONE/$D") == $(sha "$M/$D") ]] || fail "an edit that kept the size and date: $OUT"
title "Final take"
pass "an edit on the PC that kept the file's size and date arrives, and TrueForm reads its tags again"

# The rest of Review (plan section 2): keep on this phone only, put back, keep off this phone, send a changed copy.
uniq() { python -c "import os,sys; open(sys.argv[2],'wb').write(open(sys.argv[1],'rb').read()+os.urandom(16))" "$1" "$2"; }   # a copy with its own checksum
uniq "$F3" "$WORK/a.ogg"; sh "mkdir -p '$PHONE/Phone Only'"; push "$WORK/a.ogg" "$PHONE/Phone Only/a.ogg"
state | J "assert d['decisions']==['ADDED Music/Phone Only/a.ogg'], d" || fail "an addition here noticed"
cmd sync_decide --es kind ADDED --es action keep >/dev/null
OUT=$(run_sync); echo "$OUT" | J "assert d['decisions']==[] and d['phoneOnly']==1, d" || fail "kept on this phone only: $OUT"
[[ ! -e "$M/Phone Only" ]] || fail "never sent to the PC"
sh "rm '$PHONE/$V'"
state | J "assert d['decisions']==['DELETED Music/$V'], d" || fail "a delete here noticed"
cmd sync_decide --es kind DELETED --es action putback >/dev/null; sleep 2; OUT=$(idle)
[[ $(psha "$PHONE/$V") == $(sha "$M/$V") ]] || fail "put back: $OUT"
L="Northern Static/Glass Harbor/02 Low Tide.mp3"
sh "rm '$PHONE/$L'"
state | J "assert d['decisions']==['DELETED Music/$L'], d" || fail "another delete here noticed"
cmd sync_decide --es kind DELETED --es action keepoff >/dev/null
OUT=$(run_sync); echo "$OUT" | J "assert d['decisions']==[], d" || fail "kept off: $OUT"
[[ -z $(sh "ls '$PHONE/$L' 2>/dev/null") && -f "$M/$L" ]] || fail "off this phone, still on the PC"
A="Slow Comet/First/01 Arrival.mp3"
python -c "import sys; open(sys.argv[2],'wb').write(open(sys.argv[1],'rb').read()+b'TAGS'*8)" "$M/$A" "$WORK/arrival.mp3"
push "$WORK/arrival.mp3" "$PHONE/$A"
state | J "assert d['decisions']==['CHANGED Music/$A'] and d['pcDeletable']==d['decisions'], d" || fail "a change here noticed"
T0=$(curl -sf "${C[@]}" "$S/api/v1/trash" | J "print(sum(t['original_path']=='$A' for t in d))" | tr -d '\r')
cmd sync_decide --es kind CHANGED --es action send >/dev/null
[[ $(sha "$M/$A") == $(sha "$WORK/arrival.mp3") ]] || fail "the PC has the phone's version"
curl -sf "${C[@]}" "$S/api/v1/trash" | J "assert sum(t['original_path']=='$A' for t in d)==$T0+1, d" || fail "the PC's old copy in its Trash"
state | J "assert d['decisions']==[], d" || fail "settled"
pass "Review: kept on this phone only, put back, kept off this phone, a changed copy sent (the PC's in its Trash)"

# TrueForm's Delete, from phone and PC: a folder.
cmd sync_delete --es path "$PHONE/Slow Comet" --ez pc true >/dev/null
[[ -z $(sh "ls '$PHONE/Slow Comet' 2>/dev/null") && ! -e "$M/$A" ]] || fail "deleted from phone and PC"
indexed; OUT=$(run_sync); [[ -z $(sh "ls '$PHONE/Slow Comet' 2>/dev/null") ]] || fail "it must not come back: $OUT"
pass "Delete from phone and PC: a folder goes to the PC's Trash"

# A library new on the PC: "Everything" covers it, so it lands in a folder of its own; then its drive goes away.
H="$WORK/lib/HiRes"; mkdir -p "$H/Classical"; cp "$F1" "$H/Classical/a.flac"
curl -sf "${C[@]}" "${JSON[@]}" -X POST "$S/api/v1/admin/libraries" -d "{\"name\":\"Hi-Res\",\"path\":\"$(abs "$H")\",\"writable\":true,\"music\":true}" >/dev/null   # writable: its drive marker says it's there
indexed; OUT=$(run_sync)
echo "$OUT" | J "assert d['libraries']==2 and not d['problem'], d" || fail "the new library: $OUT"
[[ $(psha "$HIRES/Classical/a.flac") == $(sha "$H/Classical/a.flac") ]] || fail "in its own folder: $OUT"
pass "a library new on the PC syncs to a folder of its own"
mv "$H/.cloudform/library.json" "$WORK/library.json.away"
mkdir -p "$M/While Away"; cp "$F2" "$M/While Away/01 Away.mp3"
indexed; OUT=$(run_sync)
mv "$WORK/library.json.away" "$H/.cloudform/library.json"
echo "$OUT" | J "assert d['offline']==['Hi-Res'] and not d['problem'], d" || fail "offline: $OUT"
[[ -n $(sh "ls '$PHONE/While Away/01 Away.mp3'") && -n $(sh "ls '$HIRES/Classical/a.flac'") ]] || fail "the other syncs, the offline one's copies stay"
pass "one library offline: its copies stay, the other syncs"

# 2,000 files: 100 albums of 20 songs (a short test song, each made unique).
python -c "
import os,sys
src=open(sys.argv[1],'rb').read()
for a in range(100):
    d=os.path.join(sys.argv[2],'Album %03d'%a); os.makedirs(d)
    for t in range(20): open(os.path.join(d,'%02d Song.mp3'%(t+1)),'wb').write(src+os.urandom(16))
" "$CORPUS/gap_a.mp3" "$M/Big Tree"
indexed; T=$SECONDS; OUT=$(run_sync 900)
echo "$OUT" | J "assert not d['problem'] and d['waiting']==0, d" || fail "2,000 files: $OUT"
[[ $(pcount "$PHONE/Big Tree") == 2000 ]] || fail "2,000 here: $(pcount "$PHONE/Big Tree")"
pass "2,000 files copied in $((SECONDS - T)) s"
# Unticked in Folders to sync: the copies leave the phone; the PC keeps everything.
RULES=$(state | J "r=d['rules']; r['$MID/Big Tree']=False; print(json.dumps(r))" | tr -d '\r')
cmd sync_rules --es json "$RULES" --es folder "$PHONE" >/dev/null
T=$SECONDS; OUT=$(run_sync 300); echo "$OUT" | J "assert not d['problem'] and d['askRemove']==0, d" || fail "unticked: $OUT"
[[ $(pcount "$PHONE/Big Tree") == 0 ]] || fail "copies left: $(pcount "$PHONE/Big Tree")"
[[ $(find "$M/Big Tree" -type f | wc -l) == 2000 ]] || fail "the PC keeps them"
pass "a folder unticked: 2,000 copies left the phone in $((SECONDS - T)) s, the PC kept them"

# A run stopped mid-download (the app killed): the next one goes on where it stopped.
python -c "
import os,sys
f=open(sys.argv[2],'wb'); f.write(open(sys.argv[1],'rb').read())
for _ in range(160): f.write(os.urandom(1<<20))
" "$F1" "$M/While Away/02 Long Mix.flac"
BIG=$(sha "$M/While Away/02 Long Mix.flac"); PART="$PHONE/.trueform/tmp/$BIG.part"
indexed; cmd sync_run >/dev/null
for _ in $(seq 1 200); do (( $(sh "stat -c %s '$PART' 2>/dev/null || echo 0") > 30000000 )) && break; sleep 0.2; done
sh "am force-stop $PKG"
P1=$(sh "stat -c %s '$PART' 2>/dev/null || echo 0")
(( P1 > 0 && P1 < 160000000 )) || fail "stopped mid-download ($P1 bytes there)"
OUT=$(run_sync 300)
[[ $(psha "$PHONE/While Away/02 Long Mix.flac") == "$BIG" ]] || fail "finished and checked: $OUT"
echo "$OUT" | J "assert any('Long Mix.flac: resuming at' in l for l in d['log']), d['log']" || fail "it went on from where it stopped"
pass "a run killed mid-download went on from $((P1 / 1048576)) MB"

# Wi-Fi off: the periodic job waits for an unmetered network ("Use mobile data" is off).
job() { sh "dumpsys jobscheduler $PKG" | python -c "
import sys,re
t=sys.stdin.read(); m=re.search(r'JOB #\S+/4101:.*?(?=\n  JOB #|\Z)', t, re.S)
print('none' if not m else ('waits' if re.search(r'Unsatisfied constraints:[^\n]*CONNECTIVITY', m.group(0)) else 'ready') + (' unmetered' if 'NOT_METERED' in m.group(0) else ''))"; }
sh "am start -W -n $PKG/dev.trueform.player.MainActivity" >/dev/null; sleep 4; idle >/dev/null
[[ $(job) == "ready unmetered" ]] || fail "the periodic job, on Wi-Fi: $(job)"
sh "svc wifi disable"; sleep 5
J1=$(job); sh "svc wifi enable"; sleep 8
[[ $J1 == "waits unmetered" ]] || fail "Wi-Fi off: $J1"
[[ $(job) == "ready unmetered" ]] || fail "Wi-Fi back: $(job)"
idle >/dev/null
pass "Wi-Fi off: the periodic job waits; back on, it may run"

curl -sf "${C[@]}" "$S/api/v1/admin/music" | J "p=d['phones'][0]; assert p['status'] and p['status']['decisions']==0, d" || fail "status on the PC"
pass "the phone's status shows on the PC"

# A family account's phone: it deletes or replaces on the PC only what its phones sent (plan section 2).
curl -sf "${C[@]}" "${JSON[@]}" -X POST "$S/api/v1/admin/users" \
  -d '{"username":"kid","display_name":"Kid","password":"another long password","is_admin":false,"library_ids":[]}' >/dev/null
KID=$(curl -sf "${C[@]}" "$S/api/v1/admin/users" | J "print([u['user']['id'] for u in d if u['user']['username']=='kid'][0])" | tr -d '\r')
curl -sf "${C[@]}" "${JSON[@]}" -X PUT "$S/api/v1/admin/music/libraries/$MID/accounts" -d "{\"account_ids\":[$KID]}" >/dev/null
K=(-b "$WORK/kid.txt" -c "$WORK/kid.txt" -H "x-cloudform: 1")
curl -sf "${K[@]}" "${JSON[@]}" -X POST "$S/api/v1/auth/login" -d '{"username":"kid","password":"another long password"}' >/dev/null
KS=$(curl -sf "${K[@]}" "${JSON[@]}" -X POST "$S/api/v1/account/totp/begin" -d '{}' | J "print(d['secret'])" | tr -d '\r')
read -r _ CODE < <(python "$CF/scripts/totp.py" "$KS" -1 | tr -d '\r')
curl -sf "${K[@]}" "${JSON[@]}" -X POST "$S/api/v1/account/totp/confirm" -d "{\"code\":\"$CODE\"}" >/dev/null || fail "kid's authenticator"
KLINK=$(curl -sf "${K[@]}" -X POST "$S/api/v1/devices/pair-code?app=trueform" | J "print(d['pair_url'])" | tr -d '\r')
cmd sync_unpair >/dev/null
cmd sync_pair --es link "${KLINK//127.0.0.1/10.0.2.2}" | J "assert d['paired'], d" || fail "kid's pairing"
cmd sync_rules --es json "{\"$MID/Velvet Motor\":true}" --es folder "$PHONE" | J "assert d['libraries']==1, d" || fail "kid chooses a folder"
OUT=$(run_sync); echo "$OUT" | J "assert d['synced']==1 and d['decisions']==[], d" || fail "kid's first run adopts: $OUT"
push "$WORK/changed.mp3" "$PHONE/$V"
state | J "assert d['decisions']==['CHANGED Music/$V'] and d['pcDeletable']==[], d" || fail "kid may not replace it"
cmd sync_decide --es kind CHANGED --es action send >/dev/null
[[ $(sha "$M/$V") != $(sha "$WORK/changed.mp3") ]] || fail "the PC refused kid's copy"
cmd sync_decide --es kind CHANGED --es action usepc >/dev/null
sh "rm '$PHONE/$V'"
state | J "assert d['decisions']==['DELETED Music/$V'] and d['pcDeletable']==[], d" || fail "kid may not delete it"
cmd sync_decide --es kind DELETED --es action deletepc >/dev/null
[[ -f "$M/$V" ]] || fail "the PC refused kid's delete"
cmd sync_decide --es kind DELETED --es action putback >/dev/null; sleep 2; idle >/dev/null
uniq "$F2" "$WORK/kid.mp3"; push "$WORK/kid.mp3" "$PHONE/Velvet Motor/Kid Song.mp3"
state | J "assert d['decisions']==['ADDED Music/Velvet Motor/Kid Song.mp3'], d" || fail "kid's song noticed"
cmd sync_decide --es kind ADDED --es action send >/dev/null
[[ -f "$M/Velvet Motor/Kid Song.mp3" ]] || fail "kid sends a song"
indexed; OUT=$(run_sync)
sh "rm '$PHONE/Velvet Motor/Kid Song.mp3'"
state | J "assert d['pcDeletable']==['DELETED Music/Velvet Motor/Kid Song.mp3'], d" || fail "kid may delete what kid sent"
cmd sync_decide --es kind DELETED --es action deletepc >/dev/null
[[ ! -e "$M/Velvet Motor/Kid Song.mp3" && -f "$M/$V" ]] || fail "kid's song in the Trash, the rest kept"
pass "a family account: refused on what others added, deletes what it sent"
echo "sync on the emulator: all passed"
