#!/bin/sh
set -eu

case " $(cat /proc/cmdline) " in
    *" ubuntuvm.display=virtio-gpu "*)
        export HOME=/root
        exec /usr/lib/xorg/Xorg :0 -auth "$XAUTHORITY" -nolisten tcp -noreset vt7
        ;;
esac

exec runuser -u ubuntu -- /usr/bin/Xtigervnc :0 -auth "$XAUTHORITY" -nolisten tcp \
    -geometry 1600x900 -depth 24 -interface 10.0.2.15 -rfbport 5900 \
    -SecurityTypes None -AlwaysShared -AcceptSetDesktopSize -SendPrimary=0 -SetPrimary=0
