#!/bin/sh
# Sets up the copy's login from AMATERASU_USER / AMATERASU_PASSWORD, then runs sshd.
set -eu

user="${AMATERASU_USER:-player}"
case "$user" in
  "" | -* | *[!a-z0-9_-]*) echo "AMATERASU_USER must be lower-case letters, digits, _ or -" >&2; exit 1 ;;
esac

if ! id "$user" >/dev/null 2>&1; then
  if id player >/dev/null 2>&1; then
    # An image built around "player" keeps its files under the new name
    usermod -l "$user" -d "/home/$user" -m player
    groupmod -n "$user" player
  else
    useradd -m -s /bin/bash "$user"
  fi
fi

if [ -n "${AMATERASU_PASSWORD:-}" ]; then
  printf '%s:%s\n' "$user" "$AMATERASU_PASSWORD" | chpasswd
else
  echo "AMATERASU_PASSWORD is not set: $user cannot log in" >&2
  usermod -L "$user"
fi

for hook in /etc/amaterasu/login.d/*.sh; do
  [ -f "$hook" ] && LOGIN_USER="$user" sh "$hook"
done

ssh-keygen -A >/dev/null
exec env -u AMATERASU_PASSWORD -u AMATERASU_USER /usr/sbin/sshd -D -e
