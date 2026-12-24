#!/usr/bin/env bash
# Builds the firmware and packs the image into the Android app
# (android/app/src/main/assets/firmware), so the app can update the modules
# without an internet connection.
#
#   tools/build-firmware.sh                  ESP32-S3, the chip of all modules
#   tools/build-firmware.sh esp32s3 esp32c3  other chips, if you use them
#
# Needs arduino-cli with the esp32 core and the libraries from the README.
#
# The images are built from a copy of the sketch with the stock network name
# and passwords, never from the ones in your working copy: a module keeps its
# own settings in flash, and your credentials must not end up in an APK.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
out="$root/build/firmware"
assets="$root/android/app/src/main/assets/firmware"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

version="$(sed -n 's/^#define FW_VERSION_MAJOR \([0-9]*\).*/\1/p' "$root/Version.h").$(sed -n 's/^#define FW_VERSION_MINOR \([0-9]*\).*/\1/p' "$root/Version.h").$(sed -n 's/^#define FW_VERSION_PATCH \([0-9]*\).*/\1/p' "$root/Version.h")"

sketch="$work/TeslaAmbientLight"
mkdir -p "$sketch" "$out" "$assets"
cp "$root"/*.ino "$root"/*.h "$root"/*.cpp "$sketch/"
sed -i -E \
  -e 's/^(const char\* ssid = ).*/\1"T3LIGHT";/' \
  -e 's/^(const char\* password = ).*/\1"12345678";/' \
  -e 's/^(const char\* passwordOTA = ).*/\1"12345678";/' \
  -e 's/^(#define AUTOSPORT_ESP32 ).*/\1false/' \
  "$sketch/TeslaAmbientLight.ino"
grep -q '^const char\* ssid = "T3LIGHT";' "$sketch/TeslaAmbientLight.ino" || { echo "Could not reset the credentials in the sketch copy" >&2; exit 1; }

# chip : board options. The modules are ESP32-S3. The others are not part of
# a release: on the C3 and the plain ESP32 the image, with Bluetooth and Wi-Fi
# OTA, needs the 1.9 MB app partition.
declare -A boards=(
  [esp32s3]="esp32:esp32:esp32s3"
  [esp32c3]="esp32:esp32:esp32c3:PartitionScheme=min_spiffs"
  [esp32]="esp32:esp32:esp32:PartitionScheme=min_spiffs"
)
chips=("${@:-esp32s3}")

files=""
for chip in ${chips[@]}; do
  fqbn="${boards[$chip]:?unknown chip $chip}"
  echo "== $chip ($fqbn)"
  arduino-cli compile --fqbn "$fqbn" --build-path "$work/build-$chip" "$sketch" | tail -n 3
  cp "$work/build-$chip/TeslaAmbientLight.ino.bin" "$out/TeslaAmbientLight-$chip.bin"
  cp "$out/TeslaAmbientLight-$chip.bin" "$assets/"
done

# The manifest lists whatever images are present, also from earlier runs.
for f in "$assets"/TeslaAmbientLight-*.bin; do
  [ -e "$f" ] && files="$files\"$(basename "$f")\","
done
printf '{"version":"%s","files":[%s]}\n' "$version" "${files%,}" > "$assets/manifest.json"
echo "Firmware $version: $out"
ls -l "$out"
