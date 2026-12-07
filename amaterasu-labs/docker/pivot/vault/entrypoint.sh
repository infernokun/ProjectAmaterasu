#!/bin/sh
set -eu
ssh-keygen -A >/dev/null
httpd -p 8080 -h /var/www -u www
exec /usr/sbin/sshd -D -e
