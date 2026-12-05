#!/bin/busybox sh

if [ "$0" = /sbin/poweroff ]; then
    # UML's mconsole can request shutdown before systemd is running.
    : > /poweroff-requested
    exit 0
fi

fail() {
    echo 'UbuntuVM integration boot-failed'
    /bin/busybox sync
    /bin/busybox poweroff -f
    exit 1
}

# The desktop UML kernel has devtmpfs, UBD and ext4 built in.
/bin/busybox mount -t devtmpfs devtmpfs /dev || fail
exec </dev/console >/dev/console 2>&1
/bin/busybox mount -t proc proc /proc || fail
/bin/busybox mount -t sysfs sysfs /sys || fail
/bin/busybox mount -t ext4 -o rw /dev/ubda /root || fail
/bin/busybox mount -t tmpfs -o mode=0755 tmpfs /root/run || fail
/bin/busybox mkdir /root/run/ubuntuvm-update || fail
/bin/busybox mount -o bind /update /root/run/ubuntuvm-update || fail
for mountpoint in dev proc sys; do
    /bin/busybox mount -o move "/$mountpoint" "/root/$mountpoint" || fail
done

if [ ! -e /poweroff-requested ]; then
    for argument in $(/bin/busybox cat /root/proc/cmdline); do
        if [ "$argument" = ubuntuvm.grow_root=1 ]; then
            echo 'UbuntuVM disk growing'
            if /bin/busybox chroot /root /sbin/resize2fs /dev/ubda; then
                echo 'UbuntuVM disk grown'
            else
                echo 'UbuntuVM disk grow-failed'
            fi
            break
        fi
    done
    /bin/busybox chroot /root /bin/sh /run/ubuntuvm-update/install.sh ||
        echo 'UbuntuVM integration failed'
fi
/bin/busybox umount /root/run/ubuntuvm-update || fail
/bin/busybox rmdir /root/run/ubuntuvm-update || fail
if [ -e /poweroff-requested ]; then
    exec /bin/busybox switch_root /root /sbin/init --unit=poweroff.target
fi
echo 'UbuntuVM integration desktop'
exec /bin/busybox switch_root /root /sbin/init
