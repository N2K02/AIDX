#!/usr/bin/env bash
# Match the public label to the actual signed manifest without changing the
# legacy internal run tag, monotonic versionCode, or intentional debug lane.
set -euo pipefail
fail() { echo "::error::Release version contract: $*" >&2; exit 1; }
[[ "$APP" == AIDX ]] || fail "Unexpected app name"
[[ "$VERSION" =~ ^[0-9]+\.[0-9]$ ]] || fail "Invalid base version"
[[ "$VERSION_CODE" =~ ^[1-9][0-9]*$ ]] || fail "Missing numeric versionCode"
suffix="${VERSION_SUFFIX:-}"
case "$GITHUB_EVENT_NAME" in
  pull_request)
    [[ "$BUILD_VARIANT" == Debug ]] || fail "Unexpected experimental build type"
    [[ "$suffix" =~ ^-experimental\.[1-9][0-9]{0,4}$ ]] || fail "Missing standardized experimental suffix"
    [[ "$suffix" == "-experimental.${EXPERIMENTAL_NUMBER:-}" ]] || fail "Suffix differs from allocated experimental sequence"
    [[ "$APK_NAME" == "$APP-$VERSION$suffix" ]] || fail "APK filename differs from standardized experimental version"
    [[ "$EXPERIMENTAL_TITLE" == "$APP $VERSION$suffix" ]] || fail "Release title differs from standardized experimental version"
    expected="$VERSION$suffix-debug"
    ;;
  push|workflow_dispatch)
    [[ "$BUILD_VARIANT" == Release && -z "$suffix" ]] || fail "Stable build must not carry experimental or debug suffix"
    [[ "$APK_NAME" == "$APP-$VERSION" ]] || fail "Stable filename differs from version"
    expected="$VERSION"
    ;;
  *) fail "Unsupported event" ;;
esac

case "${1:-expected}" in
  expected) printf '%s\n' "$expected" ;;
  verify)
    package=$(sed -n '/^package: /p' <<< "${2:?Missing aapt badging output}")
    [[ "$package" == "package: name='com.aidx.app' "* ]] || fail "Unexpected package ID in signed APK"
    [[ "$package" != *$'\n'* ]] || fail "Multiple package entries"
    [[ "$package" == *" versionCode='$VERSION_CODE'"* ]] || fail "Signed APK versionCode differs from allocated versionCode"
    [[ "$package" == *" versionName='$expected'"* ]] || fail "Signed APK versionName differs from $expected"
    echo "Verified signed APK package + versionName=$expected + versionCode=$VERSION_CODE"
    ;;
  *) fail "Expected expected or verify" ;;
esac
