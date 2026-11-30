#!/bin/sh
# Build Marble for Android and publish it as a GitHub release of github.com/sybenx/marble
# (which Obtainium follows), with one APK, Marble.apk: one file per release, so Obtainium
# never has to ask which, and https://github.com/sybenx/marble/releases/latest/download/Marble.apk
# is always the newest. Marble-<version>.apk stays on this Mac only. Every build is signed with the same key, so each one installs over
# the last.
#
#   ./release.sh        (bump versionCode and versionName in android/app/build.gradle.kts first)
set -e
cd "$(dirname "$0")"
# QRST's Kotlin library is built from the qr-secret-transfer submodule, at the commit this
# repository records. Always brought to that commit (a merge that moved it leaves the old
# one checked out).
git submodule update --init
export ANDROID_HOME=${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}
VERSION=$(sed -n 's/.*versionName = "\(.*\)"/\1/p' android/app/build.gradle.kts)
[ -n "$VERSION" ] || { echo "no versionName"; exit 1; }
[ -e "Marble-$VERSION.apk" ] && { echo "Marble-$VERSION.apk already exists: bump the version first"; exit 1; }
# Release only what's committed: unfinished edits someone is still working on must not ship.
[ -z "$(git status --porcelain --ignore-submodules=dirty)" ] || { git status --short; echo "uncommitted changes: commit or stash them first"; exit 1; }

# The trunk first: signing (every signer test, a real box signing with FROST, a child, a follow-list wipe held) and
# the in-app browser's JVM tests. Then the side features: notes, then search.
tools/trunk-smoke.sh || { echo "trunk smoke test failed: not releasing"; exit 1; }
# Notes must sync between clients before anything ships (Android ↔ Web, a fresh install, a signer that refuses once).
tools/notes-sync-smoke.sh || { echo "notes sync smoke test failed: not releasing"; exit 1; }
# Search must find what you typed, on web and Android (fake relays at their worst, then the public ones, read only).
tools/search-smoke.sh || { echo "search smoke test failed: not releasing"; exit 1; }

(cd android && JAVA_HOME=${JAVA_HOME:-/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home} ./gradlew -q :app:assembleRelease)
rm -f Marble-*.apk Marble.apk
# Signed with the app's release key (kept off the repo, in $COSIGN_KEYS), with the
# lineage that proves it took over from the debug key the first builds were signed
# with, so every build still installs over the last (APK key rotation, Android 9+).
KEYS=${COSIGN_KEYS:-$HOME/cosign-release}
if [ -f "$KEYS/cosign-release.jks" ]; then
  BT=$(ls -d ${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}/build-tools/* | sort -V | tail -1)
  JAVA_HOME=${JAVA_HOME:-/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home} "$BT/apksigner" sign \
    --ks "$KEYS/old-debug.keystore" --ks-pass pass:android --ks-key-alias androiddebugkey --key-pass pass:android \
    --next-signer --ks "$KEYS/cosign-release.jks" --ks-pass "file:$KEYS/password.txt" --ks-key-alias cosign \
    --lineage "$KEYS/lineage.bin" --rotation-min-sdk-version 28 \
    --out "Marble-$VERSION.apk" android/app/build/outputs/apk/release/app-release.apk
  rm -f "Marble-$VERSION.apk.idsig"
else
  echo "no release key in $KEYS: signing with the debug key"; cp android/app/build/outputs/apk/release/app-release.apk "Marble-$VERSION.apk"
fi
cp "Marble-$VERSION.apk" Marble.apk

git add -A
git diff --cached --quiet || git commit -q -m "Release Marble $VERSION

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
# Push even when there was nothing to commit: the release tag is made from origin's main.
git push -q origin main || { echo "push failed: not releasing"; exit 1; }
# Notes: release-notes/<version>.md if there is one, then the same lines every release has.
NOTES="Android build of Marble $VERSION. Install over the previous version; your account stays on your phone.

Updating from 0.11.0 or older with Obtainium: 0.11.1 moved to a new signing certificate (Android's rotation, which keeps your data). Obtainium warns that the certificate changed; choose Install anyway, or install this version once from https://github.com/sybenx/marble/releases/latest/download/Marble.apk. Either way your account stays. Don't uninstall."
[ -f "release-notes/$VERSION.md" ] && NOTES="$(cat "release-notes/$VERSION.md")

$NOTES"
gh release create "v$VERSION" Marble.apk --repo sybenx/marble --title "Marble $VERSION" --notes "$NOTES"
echo "Marble $VERSION is at https://github.com/sybenx/marble/releases/latest/download/Marble.apk"
