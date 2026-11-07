#!/usr/bin/env bash
set -euo pipefail

root=$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
version='25.0.5+8'
sha256='68982529869257d0ee6b824ec5aa270ff8b118bb438670da0b97ebdab178d7fb'
archive_name='OpenJDK25U-jdk_x64_linux_hotspot_25.0.5_8.tar.gz'
url="https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.5%2B8/$archive_name"
target="$root/build/toolchains/jdk-25"
archive="$root/build/downloads/$archive_name"

if [[ $(uname -s) != Linux || $(uname -m) != x86_64 ]]; then
    printf 'Kons requires Linux x86_64; this JDK archive is not portable.\n' >&2
    exit 1
fi

if [[ -d "$target" ]]; then
    if [[ -x "$target/bin/java" && -x "$target/bin/javac" && -f "$target/.kons-sha256" ]] &&
        [[ $(<"$target/.kons-sha256") == "$sha256" ]]; then
        printf '%s\n' "$target"
        exit 0
    fi
    printf 'Refusing to replace an unrecognized JDK directory: %s\n' "$target" >&2
    exit 1
fi

mkdir -p "$root/build/downloads" "$root/build/toolchains"
staging=$(mktemp -d "$root/build/toolchains/.jdk-25.XXXXXXXX")
download=''
cleanup() {
    rm -rf -- "$staging"
    if [[ -n "$download" ]]; then rm -f -- "$download"; fi
}
trap cleanup EXIT

if [[ ! -f "$archive" ]]; then
    download=$(mktemp "$root/build/downloads/.jdk-25.XXXXXXXX")
    printf 'Downloading Temurin %s for the local build.\n' "$version" >&2
    curl --fail --location --silent --show-error --proto '=https' --output "$download" "$url"
    printf '%s  %s\n' "$sha256" "$download" | sha256sum --check --status
    mv -- "$download" "$archive"
    download=''
fi
printf '%s  %s\n' "$sha256" "$archive" | sha256sum --check --status

tar --extract --gzip --file "$archive" --directory "$staging" --strip-components=1
if [[ ! -x "$staging/bin/java" || ! -x "$staging/bin/javac" ]]; then
    printf 'The verified archive does not contain the expected JDK executables.\n' >&2
    exit 1
fi
printf '%s\n' "$sha256" > "$staging/.kons-sha256"
mv -- "$staging" "$target"
printf '%s\n' "$target"
