#!/bin/sh
set -eu

ip link set lo up
for candidate in /sys/class/net/eth* /sys/class/net/en* /sys/class/net/vec0; do
    if [ -e "$candidate" ]; then
        interface=${candidate##*/}
        break
    fi
done
: "${interface:?UbuntuVM network interface not found}"
ip link set "$interface" up
ip address replace 10.0.2.15/24 dev "$interface"
ip route replace default via 10.0.2.2 dev "$interface"

dns=$(sed -n 's/.* podroid\.dns=\([^ ]*\).*/\1/p' /proc/cmdline)
rm -f /etc/resolv.conf
{
    printf '%s\n' "$dns" | tr ',' '\n'
    printf '%s\n' 10.0.2.3 1.1.1.1 8.8.8.8
} | awk -F. '
    NF == 4 && $1 != 127 {
        for (i = 1; i <= 4; i++) {
            if ($i !~ /^[0-9]+$/ || $i > 255) next
        }
        if (!seen[$0]++ && count++ < 3) print "nameserver " $0
    }
' > /etc/resolv.conf

echo 'Network found' > /dev/console
