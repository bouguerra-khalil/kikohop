#!/bin/bash
# Builds, verifies and uploads KikoHop.apk to the GitHub Release v<versionName>.
#
#   ./release.sh                      create the release as a DRAFT, or replace the APK on an existing one
#   ./release.sh --notes-file FILE    use FILE as the release notes (new releases only)
#   ./release.sh --publish            also publish the release (makes .../releases/latest/download/KikoHop.apk point at it)
#
# Uses the GitHub account in KIKOHOP_GH_USER (default bouguerra-khalil) through `gh auth token -u`,
# without changing gh's active account. Signing settings: see app/build.sh.
set -euo pipefail
cd "$(dirname "$0")"

REPO=bouguerra-khalil/kikohop
GH_USER=${KIKOHOP_GH_USER:-bouguerra-khalil}
BT=/opt/homebrew/share/android-commandlinetools/build-tools/35.0.0
# SHA-256 of the release signing certificate. Updates only install over an APK signed with the same key.
CERT_SHA256=8fd359c4e256bfd09201be146b5501a9840c4bbc69b8ba83b6ce368d052cbd56

PUBLISH=0 NOTES=""
while [ $# -gt 0 ]; do
  case "$1" in
    --publish) PUBLISH=1 ;;
    --notes-file) NOTES=$2; shift ;;
    *) echo "unknown option: $1"; exit 2 ;;
  esac
  shift
done

export GH_TOKEN=${GH_TOKEN:-$(gh auth token -u "$GH_USER")}
LOGIN=$(gh api user --jq .login)
[ "$LOGIN" = "$GH_USER" ] || { echo "gh is authenticated as $LOGIN, expected $GH_USER"; exit 1; }

app/build.sh

APK=app/yt2st.apk
$BT/apksigner verify --print-certs "$APK" | grep -q "SHA-256 digest: $CERT_SHA256" \
  || { echo "$APK is not signed with the release key ($CERT_SHA256)"; exit 1; }
VERSION=$($BT/aapt2 dump badging "$APK" | sed -n "s/.*versionName='\([^']*\)'.*/\1/p")
[ -n "$VERSION" ] || { echo "could not read versionName"; exit 1; }
TAG=v$VERSION

mkdir -p dist
cp "$APK" dist/KikoHop.apk
echo "Built dist/KikoHop.apk ($TAG, $(wc -c < dist/KikoHop.apk | tr -d ' ') bytes)"

if gh release view "$TAG" -R "$REPO" >/dev/null 2>&1; then
  gh release upload "$TAG" dist/KikoHop.apk -R "$REPO" --clobber
  echo "Replaced KikoHop.apk on release $TAG"
else
  args=(--draft --title "KikoHop $VERSION" --target main)
  if [ -n "$NOTES" ]; then args+=(--notes-file "$NOTES"); else args+=(--notes "KikoHop $VERSION. Install: see the README."); fi
  gh release create "$TAG" dist/KikoHop.apk -R "$REPO" "${args[@]}"
  echo "Created draft release $TAG"
fi

if [ "$PUBLISH" = 1 ]; then
  gh release edit "$TAG" -R "$REPO" --draft=false --latest
  echo "Published $TAG"
fi
gh release view "$TAG" -R "$REPO" --json url,isDraft,assets --jq '{url, isDraft, assets: [.assets[].name]}'
