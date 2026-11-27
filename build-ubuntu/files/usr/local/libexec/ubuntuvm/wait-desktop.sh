#!/bin/sh
set -eu
until xprop -root _NET_SUPPORTING_WM_CHECK 2>/dev/null | grep -q 'window id # 0x'; do
    sleep 1
done
echo 'Ready!'
