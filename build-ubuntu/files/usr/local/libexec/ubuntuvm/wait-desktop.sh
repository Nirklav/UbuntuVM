#!/bin/sh
set -eu
started=$(date +%s)
desktop_uid=$(id -u ubuntu)
# GNOME Shell logs this event after its startup animation completes.
until journalctl --boot --since="@$started" --lines=1 --output=cat --quiet \
    _UID="$desktop_uid" MESSAGE_ID=f3ea493c22934e26811cd62abe8e203a | grep -q .; do
    sleep 1
done
echo 'Ready!'
