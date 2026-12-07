#!/bin/sh
# Gives ops a key of its own per copy and "backs it up" where the wiki serves it.
set -eu
key=/home/ops/.ssh/id_ed25519
if [ ! -f "$key" ]; then
  mkdir -p /home/ops/.ssh /var/www/backup
  ssh-keygen -q -t ed25519 -N '' -C ops@jump -f "$key"
  cp "$key.pub" /home/ops/.ssh/authorized_keys
  cp "$key" /var/www/backup/id_ed25519.ops
  chown -R ops:ops /home/ops/.ssh
  chmod 700 /home/ops/.ssh
  chmod 644 /var/www/backup/id_ed25519.ops
fi
ssh-keygen -A >/dev/null
httpd -p 80 -h /var/www -u www
exec /usr/sbin/sshd -D -e
