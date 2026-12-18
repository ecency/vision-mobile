#!/usr/bin/env bash
# Screenshots of one screen of the installed debug apps for a design check, opened by debug launch arguments (no
# coordinate taps), in the system's light and dark appearance, then one HTML page of every shot in a folder.
#
#   shots.sh [--platform ios|android|both] [--themes light,dark] [--wait 8] [--fresh] [--scroll] OUT NAME [KEY=VALUE ...]
#   shots.sh --page OUT [TITLE]
#
# KEY=VALUE becomes `-KEY VALUE` on iOS and an extra on Android: true/false are YES/NO on iOS and `--ez`, whole numbers
# `--ei`, the rest `--es`. A type suffix forces the Android extra: KEY:l=3000 (long), KEY:i=, KEY:s=, KEY:z=.
# Prefix a key with ios. or android. to send it to one platform only:
#   shots.sh OUT settings openScreen=settings
#   shots.sh OUT governance ios.startTab=WALLET ios.demoGovernance=inactive android.walletTab=true android.demoGovernance=true
#   shots.sh OUT community openScreen=route:COMMUNITY:hive-125125
# Every launch is the offline fake-data app with two signed-in demo accounts: iOS -fakeData YES -seedAccounts YES,
# Android --ez demoAuth true --ez seedAccounts true --ez acceptTerms true.
#
# The apps must be installed first, from the checkout under review: scripts/ios-sim.sh and scripts/android-emu.sh.
# Simulator: ECENCY_SIM_NAME (default "Ecency Spike"), ECENCY_SIM_DISPLAY for a two-screen device (as ios-sim.sh).
# Device: whatever adb talks to (ANDROID_SERIAL picks one). The system appearance is put back afterwards, also on Ctrl-C.
# --scroll (Android) swipes the screen up once before the shot, for content under a tall header (iOS screens pin
# by their own debug entry). --fresh clears the Android app's data first (`pm clear`): the demo launch keeps settings and dismissed cards from
# earlier runs, while iOS fake data starts from a fresh store every launch.
set -euo pipefail

IOS_ID=app.esteem.mobile.ios
ANDROID_ID=app.esteem.mobile.android

page() {
  local out="$1" title="${2:-Design check}"
  python3 -I - "$out" "$title" <<'EOF'
import base64, html, os, re, subprocess, sys, tempfile
out, title = sys.argv[1], sys.argv[2]
shots = sorted(f for f in os.listdir(out) if re.match(r'.+-(ios|android)-(light|dark)\.png$', f))
if not shots: sys.exit(f'no NAME-<ios|android>-<light|dark>.png files in {out}')
names = []
for f in shots:
    n = re.sub(r'-(ios|android)-(light|dark)\.png$', '', f)
    if n not in names: names.append(n)
# every platform and theme: a missing one shows as "not taken" instead of disappearing
cols = [(p, t) for p in ('ios', 'android') for t in ('light', 'dark')]
def img(path):
    # 900 px tall at most keeps the page small; the full size files stay in the folder.
    with tempfile.TemporaryDirectory() as d:
        small = os.path.join(d, 's.jpg')
        subprocess.run(['sips', '-Z', '900', '-s', 'format', 'jpeg', '-s', 'formatOptions', '80', path, '--out', small], check=True, capture_output=True)
        return base64.b64encode(open(small, 'rb').read()).decode()
label = {'ios': 'iOS', 'android': 'Android'}
import time
mtimes = {f: os.path.getmtime(os.path.join(out, f)) for f in shots}
def run_of(f):
    try: return open(os.path.join(out, f + '.run')).read().strip()
    except OSError: return ''
rows = []
for n in names:
    cells = []
    mine = [f for f in shots if re.sub(r'-(ios|android)-(light|dark)\.png$', '', f) == n]
    # the latest ATTEMPT on this screen (written when a run starts), so a run that failed before any shot still
    # marks the shots it did not replace
    try: latest_run = open(os.path.join(out, f'.attempt-{n}')).read().strip()
    except OSError: latest_run = ''
    by_run = bool(latest_run) or any(run_of(f) for f in mine)
    if not latest_run and by_run: latest_run = run_of(max(mine, key=lambda f: mtimes[f]))
    for p, t in cols:
        base = f'{n}-{p}-{t}.png'
        f = os.path.join(out, base)
        if not os.path.exists(f):
            cells.append('<figure class="none">not taken</figure>'); continue
        # a shot not taken by the latest run of its screen (a platform or theme failed, was skipped or retaken alone)
        # is flagged; folders from before the .run files fall back to "10 minutes older than the newest"
        if by_run: old = run_of(base) != latest_run
        else: old = max(mtimes[f] for f in mine) - mtimes[base] > 600
        stamp = time.localtime(mtimes[base])
        when = time.strftime('%H:%M' if time.strftime('%Y%m%d', stamp) == time.strftime('%Y%m%d') else '%b %d %H:%M', stamp)
        cap = f'{label[p]} · {t} · {when}' + (' · <b>earlier run</b>' if old else '')
        cells.append(f'<figure class="{"old" if old else ""}"><img alt="{html.escape(n)}, {label[p]}, {t}" src="data:image/jpeg;base64,{img(f)}"><figcaption>{cap}</figcaption></figure>')
    rows.append(f'<section><h2>{html.escape(n)}</h2><div class="row">{"".join(cells)}</div></section>')
page = f'''<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>{html.escape(title)}</title><style>
:root{{color-scheme:light dark;font-family:system-ui,sans-serif}}body{{margin:24px}}h1{{font-size:20px}}h2{{font-size:15px;margin:28px 0 8px}}
.row{{display:flex;gap:16px;overflow-x:auto;align-items:flex-start}}figure{{margin:0;flex:0 0 auto}}
img{{height:min(70vh,720px);border-radius:12px;border:1px solid #8884}}figcaption{{font-size:12px;opacity:.7;margin-top:4px}}
.old img{{outline:3px solid #d33}}.none{{width:200px;height:200px;display:grid;place-items:center;border:1px dashed #8886;border-radius:12px;font-size:12px;opacity:.6}}
</style></head><body><h1>{html.escape(title)}</h1>{"".join(rows)}</body></html>'''
open(os.path.join(out, 'index.html'), 'w').write(page)
print(os.path.join(out, 'index.html'))
if len(page) > 15_000_000: print('warning: page over 15 MB, too big to publish in one file: split the shots into two folders', file=sys.stderr)
EOF
}

if [[ "${1:-}" == "--page" ]]; then
  [[ -n "${2:-}" ]] || { echo "usage: shots.sh --page OUT [TITLE]" >&2; exit 2; }
  page "$2" "${3:-Design check}"
  exit 0
fi

platform=both themes=light,dark wait=8 fresh=0 scroll=0
while [[ "${1:-}" == --* ]]; do
  case "$1" in
    --platform) platform="${2:-}"; shift 2 ;;
    --themes) themes="${2:-}"; shift 2 ;;
    --wait) wait="${2:-}"; shift 2 ;;
    --fresh) fresh=1; shift ;;
    --scroll) scroll=1; shift ;;
    *) echo "unknown option $1" >&2; exit 2 ;;
  esac
done
case "$platform" in ios|android|both) ;; *) echo "--platform: ios, android or both" >&2; exit 2 ;; esac
[[ -n "${themes//,/}" ]] || { echo "--themes: light and/or dark, comma separated" >&2; exit 2; }
for theme in ${themes//,/ }; do
  case "$theme" in light|dark) ;; *) echo "--themes: light and/or dark, comma separated" >&2; exit 2 ;; esac
done
[[ "$wait" =~ ^[0-9]+$ ]] || { echo "--wait: whole seconds" >&2; exit 2; }
[[ $# -ge 2 ]] || { sed -n '2,24p' "$0" | sed 's/^# \{0,1\}//'; exit 2; }
out="$1" name="$2"; shift 2
[[ "$name" =~ ^[A-Za-z0-9._-]+$ ]] || { echo "NAME: letters, digits, . _ - only" >&2; exit 2; }
mkdir -p "$out"

# Android's `am start` arguments go through the device's shell: each one is single quoted for it.
quote() { printf "'%s'" "${1//\'/\'\\\'\'}"; }
ios_args=(-fakeData YES -seedAccounts YES)
android_args="--ez demoAuth true --ez seedAccounts true --ez acceptTerms true"
for kv in "$@"; do
  [[ "$kv" == *=* ]] || { echo "not KEY=VALUE: $kv" >&2; exit 2; }
  key="${kv%%=*}" value="${kv#*=}" only="" type=""
  case "$key" in ios.*) only=ios; key="${key#ios.}" ;; android.*) only=android; key="${key#android.}" ;; esac
  case "$key" in *:[lisz]) type="${key##*:}"; key="${key%:*}" ;; esac
  [[ "$key" =~ ^[A-Za-z][A-Za-z0-9_]*$ ]] || { echo "bad key: $key" >&2; exit 2; }
  if [[ "$only" != android ]]; then
    case "$value" in true) ios_args+=("-$key" YES) ;; false) ios_args+=("-$key" NO) ;; *) ios_args+=("-$key" "$value") ;; esac
  fi
  if [[ "$only" != ios ]]; then
    if [[ -z "$type" ]]; then
      case "$value" in true|false) type=z ;; *) [[ "$value" =~ ^-?[0-9]+$ ]] && type=i || type=s ;; esac
    fi
    android_args+=" --e$type $(quote "$key") $(quote "$value")"
  fi
done

ios_udid="" ios_before="" android_before=""
run_id="$(date +%s)-$$"   # written beside each shot, so the page can tell shots of this run from earlier ones
tmp="$(mktemp "${TMPDIR:-/tmp}/shot.XXXXXX")"
# a shot replaces the named file only once it is written, so a failed run never deletes an earlier good one
keep() { [[ -s "$tmp" ]] && mv "$tmp" "$1" && tmp="$(mktemp "${TMPDIR:-/tmp}/shot.XXXXXX")"; }
# each step on its own: one device that cannot be restored never stops the rest of the cleanup
restore() {
  if [[ -n "$ios_udid" && -n "$ios_before" ]]; then
    xcrun simctl ui "$ios_udid" appearance "$ios_before" >/dev/null 2>&1 || echo "iOS: appearance not restored to $ios_before" >&2
  fi
  case "$android_before" in
    yes|no|auto) adb shell cmd uimode night "$android_before" >/dev/null 2>&1 || echo "Android: night mode not restored to $android_before" >&2 ;;
  esac
  rm -f "$tmp" || true
  return 0
}
trap restore EXIT
trap 'exit 130' INT TERM

shoot_ios() {
  local sim="${ECENCY_SIM_NAME:-Ecency Spike}" container theme file
  ios_udid="$(xcrun simctl list devices booted | grep -F "$sim (" | grep -oE '[0-9A-F-]{36}' | head -1 || true)"
  [[ -n "$ios_udid" ]] || { echo "iOS: simulator \"$sim\" is not booted (scripts/ios-sim.sh)" >&2; return 1; }
  container="$(xcrun simctl get_app_container "$ios_udid" "$IOS_ID" 2>/dev/null)" \
    || { echo "iOS: app not installed on \"$sim\" (scripts/ios-sim.sh)" >&2; return 1; }
  echo "iOS: \"$sim\", app installed $(stat -f '%Sm' "$container")"
  ios_before="$(xcrun simctl ui "$ios_udid" appearance 2>/dev/null)" || true
  case "$ios_before" in light|dark) ;; *) ios_before=""; echo "iOS: cannot read the appearance to put it back, not changing it" >&2; return 1 ;; esac
  for theme in ${themes//,/ }; do
    file="$out/$name-ios-$theme.png"
    : > "$tmp"
    xcrun simctl ui "$ios_udid" appearance "$theme" || { echo "iOS: appearance $theme refused" >&2; return 1; }
    xcrun simctl terminate "$ios_udid" "$IOS_ID" >/dev/null 2>&1 || true
    xcrun simctl launch "$ios_udid" "$IOS_ID" "${ios_args[@]}" >/dev/null || { echo "iOS: launch failed" >&2; return 1; }
    sleep "$wait"
    if [[ -n "${ECENCY_SIM_DISPLAY:-}" ]]; then
      xcrun simctl io "$ios_udid" screenshot --type=png --display="$ECENCY_SIM_DISPLAY" "$tmp" >/dev/null 2>&1
    else
      # one screen needs no choice; several (iPhone Duo) fail without one: the main (outer) screen, as ios-sim.sh
      xcrun simctl io "$ios_udid" screenshot --type=png "$tmp" >/dev/null 2>&1 \
        || xcrun simctl io "$ios_udid" screenshot --type=png --display=primary "$tmp" >/dev/null 2>&1
    fi
    keep "$file" || { echo "iOS: no screenshot written for $theme" >&2; return 1; }
    echo "$run_id" > "$file.run" || { echo "cannot write $file.run" >&2; return 1; }
    echo "  $file"
  done
}

shoot_android() {
  local theme file
  adb get-state >/dev/null 2>&1 || { echo "Android: no device (scripts/android-emu.sh)" >&2; return 1; }
  adb shell pm path "$ANDROID_ID" >/dev/null 2>&1 || { echo "Android: app not installed (scripts/android-emu.sh)" >&2; return 1; }
  echo "Android: $(adb get-serialno), app $(adb shell dumpsys package "$ANDROID_ID" | grep -m1 lastUpdateTime | tr -d '\r' | xargs)"
  if [[ "$fresh" == 1 ]]; then
    # release builds and the RN app share the id: clear only a debug build, never someone's real data
    local pkginfo; pkginfo="$(adb shell dumpsys package "$ANDROID_ID" 2>/dev/null)" || pkginfo=""
    [[ "$(grep -E '^ *(pkgFlags|flags)=\[' <<<"$pkginfo" | head -1)" == *DEBUGGABLE* ]] \
      || { echo "Android: --fresh refused: the installed $ANDROID_ID is not a debug build" >&2; return 1; }
    adb shell pm clear "$ANDROID_ID" >/dev/null || { echo "Android: pm clear failed" >&2; return 1; }
  fi
  android_before="$(adb shell cmd uimode night 2>/dev/null | tr -d '\r' | awk '{print $NF}')" || true
  case "$android_before" in
    yes|no|auto) ;;
    *) echo "Android: night mode is '${android_before:-unreadable}', which this script cannot put back: set it to yes, no or auto first" >&2; android_before=""; return 1 ;;
  esac
  for theme in ${themes//,/ }; do
    file="$out/$name-android-$theme.png"
    : > "$tmp"
    local want=no now; [[ "$theme" == dark ]] && want=yes
    adb shell cmd uimode night "$want" >/dev/null 2>&1 || true
    now="$(adb shell cmd uimode night 2>/dev/null | tr -d '\r' | awk '{print $NF}')" || true
    [[ "$now" == "$want" ]] || { echo "Android: night mode $want refused (still ${now:-unknown})" >&2; return 1; }
    # a theme switch restarts the system UI; a launch during it times out on a loaded machine
    sleep 6
    adb shell am force-stop "$ANDROID_ID"
    local started
    # adb shell returns the remote exit status; am also reports some failures only in its output
    if ! started="$(adb shell "am start -W -n $ANDROID_ID/com.ecency.app.MainActivity $android_args" 2>&1)" \
      || [[ "$started" == *Error* || "$started" == *Exception* || "$started" != *"Status: ok"* ]]; then
      echo "Android: launch failed: ${started//$'\r'/}" >&2; return 1
    fi
    sleep "$wait"
    if [[ "$scroll" == 1 ]]; then
      # one swipe up through the middle of the screen (no element coordinates), then a moment to settle
      # `wm size` prints an "Override size" line after the physical one when a display size is set: the last line wins
      local size w h; size="$(adb shell wm size | tr -d '\r' | awk '{print $NF}' | tail -n 1)"; w="${size%x*}"; h="${size#*x}"
      if [[ ! "$w" =~ ^[0-9]+$ || ! "$h" =~ ^[0-9]+$ ]]; then echo "Android: cannot read the screen size: $size" >&2; return 1; fi
      adb shell input swipe $((w / 2)) $((h * 3 / 4)) $((w / 2)) $((h / 4)) 400 || { echo "Android: the swipe failed" >&2; return 1; }
      sleep 2
    fi
    adb exec-out screencap -p > "$tmp" || { echo "Android: screencap failed" >&2; return 1; }
    keep "$file" || { echo "Android: no screenshot written for $theme" >&2; return 1; }
    echo "$run_id" > "$file.run" || { echo "cannot write $file.run" >&2; return 1; }
    echo "  $file"
  done
}

echo "$run_id" > "$out/.attempt-$name" || { echo "cannot write $out/.attempt-$name" >&2; exit 1; }
status=0
if [[ "$platform" != android ]]; then shoot_ios || status=1; fi
if [[ "$platform" != ios ]]; then shoot_android || status=1; fi
exit "$status"
