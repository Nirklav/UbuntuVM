#!/bin/sh
set -eu
started=$(date +%s)
desktop_uid=$(id -u ubuntu)

wayland_mode=0
case " $(cat /proc/cmdline) " in
    *" ubuntuvm.display=virtio-gpu "*) wayland_mode=1 ;;
esac

window_manager() {
    if [ "$wayland_mode" -eq 1 ]; then
        runuser -u ubuntu -- busctl --address="unix:path=/run/user/$desktop_uid/bus" \
            --timeout=2s --auto-start=no get-property org.gnome.Mutter.RemoteDesktop \
            /org/gnome/Mutter/RemoteDesktop org.gnome.Mutter.RemoteDesktop Version >/dev/null 2>&1 || return 1
        ss -H -lx | grep -Fq ' /run/ubuntuvm-display/rfb ' || return 1
        printf 'wayland\n'
        return 0
    fi
    root_check=$(timeout 5s xprop -root -notype _NET_SUPPORTING_WM_CHECK 2>/dev/null) || return 1
    case "$root_check" in
        '_NET_SUPPORTING_WM_CHECK: window id # 0x'*) ;;
        *) return 1 ;;
    esac
    window=${root_check##* }
    wm_check=$(timeout 5s xprop -id "$window" -notype _NET_SUPPORTING_WM_CHECK 2>/dev/null) || return 1
    # The supporting window points to itself while the window manager is active.
    [ "$wm_check" = "$root_check" ] || return 1
    printf '%s\n' "$window"
}

session_running() {
    # This probe runs as root, but GNOME owns its D-Bus session as ubuntu.
    state=$(runuser -u ubuntu -- busctl --address="unix:path=/run/user/$desktop_uid/bus" \
        --timeout=2s --auto-start=no call org.gnome.SessionManager /org/gnome/SessionManager \
        org.gnome.SessionManager IsSessionRunning 2>/dev/null) || return 1
    [ "$state" = 'b true' ]
}

previous_wm=
stable_seconds=0
while :; do
    if wm=$(window_manager) && session_running; then
        if [ "$wm" = "$previous_wm" ]; then
            stable_seconds=$((stable_seconds + 1))
        else
            stable_seconds=0
            previous_wm=$wm
        fi
        # Prefer GNOME Shell's animation completion event when it is available.
        if journalctl --boot --since="@$started" --lines=1 --output=cat --quiet \
            _UID="$desktop_uid" MESSAGE_ID=f3ea493c22934e26811cd62abe8e203a | grep -q .; then
            break
        fi
        [ "$stable_seconds" -lt 5 ] || break
    else
        previous_wm=
    fi
    sleep 1
done
echo 'Ready!'
