#!/usr/bin/env bash
# Checks a new APK before it replaces the published one: valid signature, the WhisperGlass release
# certificate, same package, higher versionCode. (Same versionCode + versionName is allowed, so that a release run
# that stopped half-way can be repeated.)
#
# --test-key skips the certificate check. Phones refuse such an APK as an update: the old app must be
# uninstalled first.
#
# Usage: scripts/check-release-apk.sh [--test-key] <new.apk> <published.apk>
set -euo pipefail

# SHA-256 of the release certificate (every signed release up to v2.4.3). It is public data. The check
# uses this value and not the published APK, because the published APK can be a test-key build.
RELEASE_CERT=fd90d4ebbdbf7c7ef583934986e4a52a905f280d922259477148e5e10927f7f9

test_key=false
if [ "${1:-}" = "--test-key" ]; then test_key=true; shift; fi

new="${1:?usage: check-release-apk.sh <new.apk> <published.apk>}"
old="${2:?usage: check-release-apk.sh <new.apk> <published.apk>}"
sdk="${ANDROID_HOME:?ANDROID_HOME is not set}"
tools="$(ls -d "$sdk"/build-tools/*/ | sort -V | tail -1)"

fail() { echo "::error::$1"; exit 1; }
cert() { "$tools/apksigner" verify --print-certs "$1" | sed -n 's/^.*certificate SHA-256 digest: //p' | sort -u; }
badge() { "$tools/aapt2" dump badging "$1" | sed -n "s/^package:.* $2='\([^']*\)'.*/\1/p" | head -1; }
pkg() { "$tools/aapt2" dump badging "$1" | sed -n "s/^package: name='\([^']*\)'.*/\1/p" | head -1; }

new_cert="$(cert "$new")" || fail "The new APK has no valid signature."
new_code="$(badge "$new" versionCode)"; old_code="$(badge "$old" versionCode)"
new_name="$(badge "$new" versionName)"; old_name="$(badge "$old" versionName)"
new_pkg="$(pkg "$new")"; old_pkg="$(pkg "$old")"

echo "published: $old_pkg $old_name ($old_code)"
echo "new:       $new_pkg $new_name ($new_code) cert $new_cert"

[ -n "$new_cert" ] && [ -n "$new_code" ] && [ -n "$old_code" ] || fail "Could not read the APK data."
[ "$new_pkg" = "$old_pkg" ] || fail "Package name changed."
if [ "$test_key" = true ]; then
  echo "::warning::Test key: users must uninstall the old app before they install this APK."
elif [ "$new_cert" != "$RELEASE_CERT" ]; then
  fail "Not signed with the WhisperGlass release key."
fi
if [ "$new_code" -eq "$old_code" ] && [ "$new_name" = "$old_name" ]; then
  echo "Same version as published: repeat of the same release."
elif [ "$new_code" -le "$old_code" ]; then
  fail "versionCode $new_code must be higher than the published $old_code."
fi
echo "OK"
