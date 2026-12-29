#!/usr/bin/env bash
# Only for WSL on Windows. Installs an "adb" command that uses Windows' own adb.exe, because WSL itself can't see phones on
# USB. adb.exe can't read WSL's folders either, so for "adb push" the command translates the file names.
#
#   scripts/install_wsl_adb.sh            finds adb.exe in Android Studio's usual folder and installs /usr/local/bin/adb
#   ADB_EXE=/mnt/c/... scripts/install_wsl_adb.sh   uses an adb.exe from somewhere else
#   TARGET=~/bin/adb scripts/install_wsl_adb.sh     installs it somewhere else
set -euo pipefail
TARGET="${TARGET:-/usr/local/bin/adb}"

command -v wslpath >/dev/null || { echo "This is only needed in WSL on Windows."; exit 1; }
if [ -z "${ADB_EXE:-}" ]; then
  local_app_data="$(cd /mnt/c && cmd.exe /c 'echo %LOCALAPPDATA%' 2>/dev/null | tr -d '\r')"
  ADB_EXE="$(wslpath "$local_app_data")/Android/Sdk/platform-tools/adb.exe"
fi
[ -f "$ADB_EXE" ] || { echo "There's no adb.exe at $ADB_EXE. Open Android Studio once so it installs the Android SDK, or set ADB_EXE."; exit 1; }
if [ -e "$TARGET" ] && ! grep -q "adb.exe" "$TARGET"; then
  echo "$TARGET is something else already. Remove it, or set TARGET to another place on your PATH."; exit 1
fi

new="$(mktemp)"
trap 'rm -f "$new"' EXIT
{
  echo '#!/usr/bin/env bash'
  echo "# Made by SkyFold's scripts/install_wsl_adb.sh"
  printf 'WIN_ADB=%q\n' "$ADB_EXE"
  cat <<'WRAPPER'
args=()
while :; do # options that can come before the command
  case "${1:-}" in
    -s | -t) args+=("$1" "${2:-}"); shift; [ $# -eq 0 ] || shift ;;
    -d | -e) args+=("$1"); shift ;;
    *) break ;;
  esac
done
if [ "${1:-}" = push ]; then
  args+=(push)
  shift
  while [ $# -gt 1 ]; do
    if [ -e "$1" ]; then args+=("$(wslpath -w "$1")"); else args+=("$1"); fi
    shift
  done
  # the last one is the place on the phone
fi
exec "$WIN_ADB" "${args[@]}" "$@"
WRAPPER
} > "$new"
chmod 755 "$new"
if [ -w "$(dirname "$TARGET")" ]; then cp "$new" "$TARGET"; else sudo cp "$new" "$TARGET"; fi
echo "Installed $TARGET. Try: adb devices"
