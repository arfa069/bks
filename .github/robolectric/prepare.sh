#!/usr/bin/env bash
set -euo pipefail

dest=${1:?Expected a Robolectric SDK directory}
mkdir -p "$dest"

matches() {
  [[ -f "$1" ]] && printf '%s  %s\n' "$2" "$1" | sha512sum --check --status
}

fetch() {
  local jar=$1 digest=$2 version repo url
  version=${jar#android-all-instrumented-}
  version=${version%.jar}
  for repo in https://repo.maven.apache.org/maven2 https://maven-central.storage-download.googleapis.com/maven2; do
    url="$repo/org/robolectric/android-all-instrumented/$version/$jar"
    echo "Downloading $jar from $repo"
    if curl --fail --silent --show-error --location --proto '=https' \
        --connect-timeout 10 --max-time 120 --retry 1 --retry-delay 5 --retry-max-time 90 \
        --output "$dest/$jar.part" "$url" && matches "$dest/$jar.part" "$digest"; then
      mv "$dest/$jar.part" "$dest/$jar"
      return 0
    fi
    rm -f "$dest/$jar.part"
    echo "Download or SHA-512 verification failed for $url" >&2
  done
  return 1
}

while read -r digest jar; do
  if ! matches "$dest/$jar" "$digest"; then
    fetch "$jar" "$digest"
  fi
done < "$(dirname "$0")/sdks.sha512"
