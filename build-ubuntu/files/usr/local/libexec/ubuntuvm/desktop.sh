#!/bin/sh
set -eu

case " $(cat /proc/cmdline) " in
    *" ubuntuvm.display=virtio-gpu "*)
        unset DISPLAY XAUTHORITY
        export XDG_SESSION_TYPE=wayland
        export XDG_SESSION_CLASS=user
        export XDG_CURRENT_DESKTOP=ubuntu:GNOME
        export XDG_SESSION_DESKTOP=ubuntu
        export DESKTOP_SESSION=ubuntu
        export GNOME_SHELL_SESSION_MODE=ubuntu
        export XDG_VTNR=7
        exec /usr/bin/gnome-session --session=ubuntu
        ;;
esac

export DISPLAY=:0
export XAUTHORITY=/run/ubuntuvm-display/Xauthority
export XDG_SESSION_TYPE=x11
export XDG_CURRENT_DESKTOP=ubuntu:GNOME
export XDG_SESSION_DESKTOP=ubuntu-xorg
export DESKTOP_SESSION=ubuntu-xorg
export GNOME_SHELL_SESSION_MODE=ubuntu
exec /usr/bin/gnome-session --session=ubuntu
