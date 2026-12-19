#!/bin/sh
set -eu

case " $(cat /proc/cmdline) " in
    *" ubuntuvm.display=virtio-gpu "*)
        exec /usr/bin/python3 -c "import fcntl; f = open('/dev/tty0', 'rb'); fcntl.ioctl(f, 0x5606, 7)"
        ;;
esac
