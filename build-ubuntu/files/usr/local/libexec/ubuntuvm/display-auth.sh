#!/bin/sh
set -eu
umask 077
touch "$XAUTHORITY"
xauth add :0 . "$(mcookie)"
