#!/bin/sh
set -eu
export DISPLAY=:0
attempts=0
while ! result=$(timeout 5s xdpyinfo 2>&1); do
    attempts=$((attempts + 1))
    if [ "$attempts" -ge 8 ]; then
        printf 'X11 did not respond: %s\n' "$result" >&2
        exit 1
    fi
    sleep 1
done
