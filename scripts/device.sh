# Source this before using adb. It makes adb talk to the Fold only, even with other Android devices plugged in.
# For another phone, set PHONE_MODEL (a pattern for `adb shell getprop ro.product.model`) or ANDROID_SERIAL.
if [ -z "${ANDROID_SERIAL:-}" ]; then
  found="" others=""
  while read -r serial state _; do
    [ "$state" = device ] || continue
    model="$(adb -s "$serial" shell getprop ro.product.model </dev/null | tr -d '\r')"
    case "$model" in
      ${PHONE_MODEL:-SM-F*}) found="$found $serial" ;;
      *) others="$others  $serial ($model)"$'\n' ;;
    esac
  done < <(adb devices | tr -d '\r')
  if [ "$(echo $found | wc -w)" -ne 1 ]; then
    if [ -z "$found" ]; then
      echo "The Fold isn't connected. Plug it in, unlock it and allow USB debugging." >&2
    else
      echo "More than one Fold is connected:$found. Choose one with ANDROID_SERIAL=..." >&2
    fi
    [ -z "$others" ] || printf 'Other devices, left alone:\n%s' "$others" >&2
    exit 1
  fi
  ANDROID_SERIAL="${found# }"
fi
export ANDROID_SERIAL
# In WSL, adb can be Windows' own adb.exe, which only sees the variables listed here.
export WSLENV="ANDROID_SERIAL${WSLENV:+:$WSLENV}"
