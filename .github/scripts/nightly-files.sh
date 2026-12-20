#!/usr/bin/env bash
# nightly-files.sh: the files and the release notes of the nightly
# pre-release of app.
#
# The shared Nightly workflow (D-Modem/.github, nightly.yml) runs this
# script in the root of the checkout. It gives SHA (the commit), RUN_ANDROID_YML and RUN_APPLE_YML
# (the runs of android.yml and apple.yml),
# GH_TOKEN and GH_REPO.
#
# The script copies the files to publish into out/ and writes the
# release notes to notes.md. The workflow then adds SHA256SUMS to out/
# and publishes the release.
set -euo pipefail

mkdir -p out dl
: > missing
# get RUN ARTIFACT: the artifact's download in dl/ARTIFACT, or no file
get() {
  local id
  id=$(gh api "repos/$GH_REPO/actions/runs/$1/artifacts" \
    --jq ".artifacts[] | select(.name == \"$2\" and (.expired | not)) | .id" | head -1)
  if [ -n "$id" ]; then gh api "repos/$GH_REPO/actions/artifacts/$id/zip" > "dl/$2"; fi
}
# file RUN ARTIFACT NAME: an artifact that is one file ("archive: false")
file() {
  get "$1" "$2"
  if [ -s "dl/$2" ]; then mv "dl/$2" "out/$3"; else echo "- \`$3\`" >> missing; fi
}
# member RUN ARTIFACT PATH NAME: one file from a zipped artifact
member() {
  get "$1" "$2"
  if [ -s "dl/$2" ] && unzip -p "dl/$2" "$3" > "out/$4" && [ -s "out/$4" ]; then :; else
    rm -f "out/$4"; echo "- \`$4\`" >> missing
  fi
}
member "$RUN_ANDROID_YML" release apk/release/app-release.apk dmodem-android.apk
file "$RUN_ANDROID_YML" app-debug.apk dmodem-android-debug.apk
file "$RUN_APPLE_YML" DModem-unsigned.ipa dmodem-ios-unsigned.ipa
{
  echo "The newest build of \`main\`, from commit $SHA ([Android run]($GITHUB_SERVER_URL/$GH_REPO/actions/runs/$RUN_ANDROID_YML), [Apple run]($GITHUB_SERVER_URL/$GH_REPO/actions/runs/$RUN_APPLE_YML))."
  echo "This is not a stable release."
  echo
  echo "| File | What it is |"
  echo "| --- | --- |"
  echo "| \`dmodem-android.apk\` | The Android app (release build, all four ABIs) |"
  echo "| \`dmodem-android-debug.apk\` | The Android app (debug build). It has a different key: remove the release build before you install it |"
  echo "| \`dmodem-ios-unsigned.ipa\` | The iOS app, not signed. Sign it again for your device (for example with AltStore or Sideloadly) |"
  echo "| \`SHA256SUMS\` | The SHA-256 of each file |"
  if [ -s missing ]; then
    echo
    echo "This build did not make these files:"
    cat missing
  fi
} > notes.md
