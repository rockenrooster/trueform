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
run_sync() {
  cmd sync_run >/dev/null; sleep 2
  for _ in $(seq 1 90); do [[ $(state | J "print(int(d['running']))") == 0 ]] && break; sleep 1; done
  state
}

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
curl -sf "${C[@]}" "${JSON[@]}" -X POST "$S/api/v1/admin/libraries" -d "{\"name\":\"Music\",\"path\":\"$(abs "$M")\",\"writable\":true,\"music\":true}" >/dev/null
for _ in $(seq 1 40); do curl -sf "${C[@]}" "$S/api/v1/admin/music" | J "assert d['libraries'][0]['files']==4 and d['libraries'][0]['indexing']==0" 2>/dev/null && break; sleep 0.5; done
LINK=$(curl -sf "${C[@]}" -X POST "$S/api/v1/devices/pair-code?app=trueform" | J "print(d['pair_url'])" | tr -d '\r')
LINK="${LINK//127.0.0.1/10.0.2.2}"   # the emulator reaches the PC there
pass "Cloudform: music sync on, 4 files indexed, pairing code ready"

# The phone as Syncthing left it: one file the same, one changed, one only here; the app muted, its music folder set.
sh "rm -rf '$PHONE'; mkdir -p '$PHONE/Northern Static/Glass Harbor' '$PHONE/Bandcamp/Night Drive'"
push "$M/Northern Static/Glass Harbor/01 First Light.flac" "$PHONE/Northern Static/Glass Harbor/01 First Light.flac"
python -c "import sys; b=open(sys.argv[1],'rb').read(); open(sys.argv[2],'wb').write(b[:-16]+b'X'*16)" "$M/Northern Static/Glass Harbor/02 Low Tide.mp3" "$WORK/changed.mp3"
push "$WORK/changed.mp3" "$PHONE/Northern Static/Glass Harbor/02 Low Tide.mp3"
push "$F1" "$PHONE/Bandcamp/Night Drive/01 Night.flac"
sh "pm grant $PKG android.permission.READ_MEDIA_AUDIO; appops set $PKG MANAGE_EXTERNAL_STORAGE allow; am force-stop $PKG"
cmd mute >/dev/null; cmd roots --es paths "$PHONE" >/dev/null
pass "phone seeded like Syncthing left it"

cmd sync_pair --es link "$LINK" | J "assert d['paired'], d" || fail "pairing"
cmd sync_rules --es json '{"":true}' --es folder "$PHONE" | J "assert d['libraries']==1, d" || fail "choose everything"
pass "paired, everything chosen"

OUT=$(run_sync)
echo "$OUT" | J "assert not d['problem'], d; assert d['synced']==3, d; assert sorted(d['decisions'])==['ADDED Music/Bandcamp/Night Drive/01 Night.flac','CHANGED Music/Northern Static/Glass Harbor/02 Low Tide.mp3'], d" \
  || fail "first run: $OUT"
[[ $(psha "$PHONE/Velvet Motor/Paper Lanterns/01 Signal Fires.ogg") == $(sha "$M/Velvet Motor/Paper Lanterns/01 Signal Fires.ogg") ]] || fail "download"
[[ $(psha "$PHONE/Northern Static/Glass Harbor/cover.jpg") == $(sha "$M/Northern Static/Glass Harbor/cover.jpg") ]] || fail "artwork"
[[ -z $(sh "ls '$PHONE/Velvet Motor/notes.txt' 2>/dev/null") ]] || fail "only music and artwork"
[[ $(psha "$PHONE/Northern Static/Glass Harbor/02 Low Tide.mp3") == $(sha "$WORK/changed.mp3") ]] || fail "a changed copy must not be overwritten"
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

# Trueform's Delete: remove from this phone only; it stays on the PC and doesn't come back.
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

curl -sf "${C[@]}" "$S/api/v1/admin/music" | J "p=d['phones'][0]; assert p['status'] and p['status']['decisions']==0, d" || fail "status on the PC"
pass "the phone's status shows on the PC"
echo "sync on the emulator: all passed"
