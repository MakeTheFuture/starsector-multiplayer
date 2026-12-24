#!/usr/bin/env bash
# When double-clicked from a file manager (no terminal attached), reopen this
# launcher inside a terminal window so the status output is visible.
# Skipped when already running in a terminal, when re-opened by this launcher,
# with --no-terminal, or with MP_NO_TERMINAL=1.
mp_args=()
mp_no_terminal=0
for mp_a in "$@"; do
  if [ "$mp_a" = "--no-terminal" ]; then mp_no_terminal=1; else mp_args+=("$mp_a"); fi
done
set -- ${mp_args[@]+"${mp_args[@]}"}
if [ "$mp_no_terminal" != 1 ] && [ "${MP_NO_TERMINAL:-}" != 1 ] && [ "${MP_HELPER_IN_TERMINAL:-}" != 1 ] \
   && [ ! -t 0 ] && [ ! -t 1 ] && { [ -n "${DISPLAY:-}" ] || [ -n "${WAYLAND_DISPLAY:-}" ]; }; then
  export MP_HELPER_IN_TERMINAL=1
  mp_self="$(readlink -f "$0" 2>/dev/null || echo "$0")"
  for mp_term in konsole alacritty kitty gnome-terminal xfce4-terminal xterm; do
    command -v "$mp_term" >/dev/null 2>&1 || continue
    case "$mp_term" in
      xfce4-terminal) exec "$mp_term" -x bash "$mp_self" "$@" ;;
      gnome-terminal) exec "$mp_term" -- bash "$mp_self" "$@" ;;
      *) exec "$mp_term" -e bash "$mp_self" "$@" ;;
    esac
  done
fi
# Multiplayer Helper - Fourth Window (Port 19424) - Linux launcher
cd "$(dirname "$0")" || exit 1
echo "Starting Multiplayer Helper for a fourth game window on port 19424..."
echo "Starsector will automatically find this helper port (19421-19424), or you can set Helper Port to 19424 in Advanced."
echo
chmod +x ./multiplayer-helper 2>/dev/null
exec ./multiplayer-helper --bridge-port 19424 --local-game-port 19427 --identity-file "$(pwd)/guest4.key" --saves-dir "../../../../saves" --prefs-file "../../../../saves/common/prefs.xml"
