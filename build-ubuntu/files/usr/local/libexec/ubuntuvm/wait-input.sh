#!/bin/sh
set -eu

until ss -H -ltn 'sport = :5900' | grep -q .; do
    sleep 0.1
done
