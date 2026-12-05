#!/bin/sh
set -eu

until ss -H -lx | grep -Fq ' /run/ubuntuvm-display/rfb '; do
    sleep 0.1
done
