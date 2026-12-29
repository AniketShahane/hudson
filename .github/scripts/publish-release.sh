#!/usr/bin/env bash
# Publishes a build of main as a GitHub release, which is where the app looks for updates.
# Does nothing when that versionCode, or a newer one, is already out. The release stays a draft
# until its files are in place: a phone is never told of a build it cannot fetch.
# Usage: publish-release.sh hudson.apk
# Needs: GH_TOKEN, GITHUB_REPOSITORY, GITHUB_SHA, ANDROID_HOME.
set -euo pipefail
apk="$1"
tools="$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)"
info="$("$tools/aapt2" dump badging "$apk")"
code="$(sed -n "s/^package:.* versionCode='\([0-9]*\)'.*/\1/p" <<< "$info")"
name="$(sed -n "s/^package:.* versionName='\([^']*\)'.*/\1/p" <<< "$info")"
[ -n "$code" ] && [ -n "$name" ] || { echo "::error::Could not read the APK's version"; exit 1; }

# Phones refuse any other key, for good.
want=888bfc0ca73448d9ff4f2043929c73ecea73db7d543b9e368ea30eb22d309ac4
got="$("$tools/apksigner" verify --print-certs "$apk" | sed -n 's/^.*certificate SHA-256 digest: //p' | sort -u)"
[ "$got" = "$want" ] || { echo "::error::Signed with the wrong key ($got)"; exit 1; }

# What phones are offered now. None at all is the first time; any other failure must stop here.
out=0
if tag="$(gh api "repos/$GITHUB_REPOSITORY/releases/latest" --jq .tag_name 2> latest.err)"; then
  gh release download "$tag" -p update.json -O previous.json --clobber
  out="$(jq -er .versionCode previous.json)"
elif ! grep -q "HTTP 404" latest.err; then
  cat latest.err; exit 1
fi
if [ "$code" -le "$out" ]; then
  echo "Phones already have $out; this is $code. Nothing to publish."
  exit 0
fi

tag="v$name"
# A draft left by a run that was cut short.
gh api "repos/$GITHUB_REPOSITORY/releases?per_page=30" --jq '.[] | select(.draft) | .id' | while read -r id; do gh api -X DELETE "repos/$GITHUB_REPOSITORY/releases/$id"; done
mkdir -p release && cp "$apk" release/hudson.apk
jq -n --argjson code "$code" --arg name "$name" --arg notes "$(head -1 release-notes.txt)" \
  --arg url "https://github.com/$GITHUB_REPOSITORY/releases/download/$tag/hudson.apk" \
  --arg sha "$(sha256sum "$apk" | cut -d' ' -f1)" --argjson size "$(stat -c %s "$apk")" \
  '{versionCode: $code, versionName: $name, apkUrl: $url, sha256: $sha, size: $size, notes: $notes}' > release/update.json
cat release/update.json
gh release create "$tag" release/hudson.apk release/update.json --draft --target "$GITHUB_SHA" --title "Hudson $name ($code)" --notes-file release-notes.txt
gh release edit "$tag" --draft=false --latest

# As a phone does it.
for i in 1 2 3 4 5 6; do
  seen="$(curl -fsSL "https://github.com/$GITHUB_REPOSITORY/releases/latest/download/update.json" | jq -r .versionCode || true)"
  [ "$seen" = "$code" ] && break
  sleep 10
done
[ "$seen" = "$code" ] || { echo "::error::Published, but phones are still offered '$seen'"; exit 1; }
curl -fsSL "$(jq -r .apkUrl release/update.json)" | sha256sum | grep -q "$(jq -r .sha256 release/update.json)"
echo "Phones are now offered $name ($code)."
