#!/usr/bin/env bash
# Checks that a new APK can update the published one: valid signature, same signing certificate,
# same package, higher versionCode. (Same versionCode + versionName is allowed, so that a release run
# that stopped half-way can be repeated.)
#
# Usage: scripts/check-release-apk.sh <new.apk> <published.apk>
set -euo pipefail

new="${1:?usage: check-release-apk.sh <new.apk> <published.apk>}"
old="${2:?usage: check-release-apk.sh <new.apk> <published.apk>}"
sdk="${ANDROID_HOME:?ANDROID_HOME is not set}"
tools="$(ls -d "$sdk"/build-tools/*/ | sort -V | tail -1)"

fail() { echo "::error::$1"; exit 1; }
cert() { "$tools/apksigner" verify --print-certs "$1" | sed -n 's/^.*certificate SHA-256 digest: //p' | sort -u; }
badge() { "$tools/aapt2" dump badging "$1" | sed -n "s/^package:.* $2='\([^']*\)'.*/\1/p" | head -1; }
pkg() { "$tools/aapt2" dump badging "$1" | sed -n "s/^package: name='\([^']*\)'.*/\1/p" | head -1; }

new_cert="$(cert "$new")" || fail "The new APK has no valid signature."
old_cert="$(cert "$old")" || fail "The published APK has no valid signature."
new_code="$(badge "$new" versionCode)"; old_code="$(badge "$old" versionCode)"
new_name="$(badge "$new" versionName)"; old_name="$(badge "$old" versionName)"
new_pkg="$(pkg "$new")"; old_pkg="$(pkg "$old")"

echo "published: $old_pkg $old_name ($old_code) cert $old_cert"
echo "new:       $new_pkg $new_name ($new_code) cert $new_cert"

[ -n "$new_cert" ] && [ -n "$new_code" ] && [ -n "$old_code" ] || fail "Could not read the APK data."
[ "$new_pkg" = "$old_pkg" ] || fail "Package name changed."
[ "$new_cert" = "$old_cert" ] || fail "Different signing key: phones with the published app would refuse this update."
if [ "$new_code" -eq "$old_code" ] && [ "$new_name" = "$old_name" ]; then
  echo "Same version as published: repeat of the same release."
elif [ "$new_code" -le "$old_code" ]; then
  fail "versionCode $new_code must be higher than the published $old_code."
fi
echo "OK: the new APK can update the published app."
