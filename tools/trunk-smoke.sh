#!/bin/zsh
# Release smoke test for the trunk: signing. release.sh runs it first, before notes and search; nothing ships if it fails.
#   tools/trunk-smoke.sh
#
#  1. Every signer unit test (:signer:testDebugUnitTest): the policy, the tap, child keys, NIP-44, sites, the process
#     boundary. ChildTest signs as a child with the real FROST, and fails (not skips) here without the library.
#  2. Signing with a real Keykin box, on this Mac, no emulator (BoxSignSmokeTest, against a throwaway box from
#     android/tools/vaults-box.ts on 7460/7461): a new account signs a note with FROST that verifies against its key;
#     an imported key's child signs as the child, in both tiers; emptying the follow list is held for the fingerprint.
#  3. NIP-46, sites signing in (Nip46RoundTripSmokeTest, run with 1 and 2): a site talks to the signer over a WebSocket
#     relay on this Mac. A nostrconnect code gets its secret back and signs as the site's own account; a bunker secret
#     is acked once and refused to another site; DMs off refuses nip44_encrypt quietly, DMs on round-trips NIP-44 and
#     NIP-04; a request sent while the app was stopped is answered when it starts again; and a sign_event through the
#     box above is signed with FROST and verifies.
#  4. The in-app browser's JVM tests: WebRulesTest, WebSitesTest, PageRefTest (on JDK 21, as the app's tests are).
#
# The FROST library is a desktop build of ~/keykin/frost (KEYKIN_REPO), kept in ~/.cache/marble-frost; KEYKIN_FROSTLIB
# names another. Gradle and cargo run under ~/.claude/heavy-lock.sh when it's there. The box is stopped on exit,
# failure included.
set -e
cd "$(dirname "$0")/.."
ROOT=$PWD
export JAVA_HOME=${JAVA_HOME:-/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home}
export ANDROID_HOME=${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}
KEYKIN=${KEYKIN_REPO:-$HOME/keykin}
# (TRUNK_SMOKE_LOCK="" when the caller already holds a heavy-lock slot)
LOCK=${TRUNK_SMOKE_LOCK-$HOME/.claude/heavy-lock.sh}; [ -x "$LOCK" ] || LOCK=""
WORK=$(mktemp -d -t trunk-smoke)
PIDS=()
cleanup() {
  local s=$?; set +e   # (a cleanup step that finds nothing to stop must not end the cleanup)
  for p in $PIDS; do pkill -P $p 2>/dev/null; kill $p 2>/dev/null; done
  wait 2>/dev/null; rm -rf "$WORK"; exit $s
}
trap cleanup EXIT INT TERM
fail() { echo "TRUNK SMOKE FAILED: $1"; exit 1; }
START=$SECONDS

# --- The FROST library (a missing one fails the gate) ---
if [ -z "$KEYKIN_FROSTLIB" ]; then
  [ -f "$KEYKIN/frost/Cargo.toml" ] || fail "no Keykin checkout at $KEYKIN (KEYKIN_REPO): the FROST library is built from it"
  (cd "$KEYKIN/frost" && $LOCK cargo build -q --release --features jni --target-dir "$HOME/.cache/marble-frost") || fail "building the FROST library"
  KEYKIN_FROSTLIB=$(ls "$HOME/.cache/marble-frost/release/"libkeykin_frost.{dylib,so} 2>/dev/null | head -1)
fi
[ -f "$KEYKIN_FROSTLIB" ] || fail "no FROST library (KEYKIN_FROSTLIB=$KEYKIN_FROSTLIB)"
export KEYKIN_FROSTLIB

# --- A throwaway Keykin box ---
for p in 7460 7461; do lsof -nP -iTCP:$p -sTCP:LISTEN >/dev/null 2>&1 && fail "port $p is taken (another test box running?)"; done
KEYKIN_REPO=$KEYKIN bun android/tools/vaults-box.ts "$WORK/box" >"$WORK/box.log" 2>&1 & PIDS+=($!)
for i in {1..50}; do curl -sf "http://127.0.0.1:7461/code?local=1" >/dev/null 2>&1 && break; sleep 0.2; done
curl -sf "http://127.0.0.1:7461/code?local=1" >/dev/null || { cat "$WORK/box.log"; fail "the test box didn't start"; }
export TRUNK_SMOKE_BOX=http://127.0.0.1:7461

# --- 1 and 2: the signer's tests, the box ones included (--rerun: a box is new each time, never up to date) ---
echo "1. signer unit tests, 2. signing with a real box, 3. NIP-46 round trip"
(cd android && $LOCK ./gradlew -q :signer:testDebugUnitTest --rerun) || fail "signer tests (android/signer/build/reports/tests/testDebugUnitTest/index.html)"
R=android/signer/build/test-results/testDebugUnitTest
[ -f $R/TEST-cc.aaro.keykin.core.BoxSignSmokeTest.xml ] || fail "BoxSignSmokeTest didn't run"
grep -q '<skipped' $R/TEST-cc.aaro.keykin.core.BoxSignSmokeTest.xml $R/TEST-cc.aaro.keykin.core.ChildTest.xml && fail "a box or FROST test was skipped"
echo "  $(cat $R/TEST-*.xml | grep -o 'tests="[0-9]*"' | grep -o '[0-9]*' | paste -sd+ - | bc) signer tests passed, BoxSignSmokeTest and ChildTest's FROST signing included"

# --- 3: NIP-46 (ran with the signer tests above; here it is made sure it ran whole) ---
N46=$R/TEST-cc.aaro.keykin.core.Nip46RoundTripSmokeTest.xml
[ -f $N46 ] || fail "Nip46RoundTripSmokeTest didn't run"
grep -q '<skipped' $N46 && fail "a NIP-46 test was skipped (the box one needs TRUNK_SMOKE_BOX)"
echo "  NIP-46: $(grep -o 'tests="[0-9]*"' $N46 | head -1 | grep -o '[0-9]*') round trips passed, the box one included"

# --- 4: the in-app browser ---
echo "4. in-app browser JVM tests"
(cd android && $LOCK ./gradlew -q :app:testDebugUnitTest --tests cc.aaro.cosign.web.WebRulesTest --tests cc.aaro.cosign.web.WebSitesTest --tests cc.aaro.cosign.PageRefTest) || fail "browser tests (WebRulesTest, WebSitesTest, PageRefTest)"

echo "trunk smoke: all passed in $((SECONDS - START)) s"
