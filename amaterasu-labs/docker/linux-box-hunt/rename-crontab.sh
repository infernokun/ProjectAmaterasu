#!/bin/sh
# The crontab follows the login's name
set -eu
tabs=/var/spool/cron/crontabs
if [ "$LOGIN_USER" != player ] && [ -f "$tabs/player" ]; then
  mv "$tabs/player" "$tabs/$LOGIN_USER"
  chown "$LOGIN_USER:crontab" "$tabs/$LOGIN_USER"
fi
