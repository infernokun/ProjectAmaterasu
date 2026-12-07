#!/bin/sh
# Sets up the copy's login from AMATERASU_USER / AMATERASU_PASSWORD, then runs sshd.
set -eu

user="${AMATERASU_USER:-player}"
case "$user" in
  "" | -* | *[!A-Za-z0-9._-]*) echo "AMATERASU_USER may only hold letters, digits, '.', '_' and '-'" >&2; exit 1 ;;
esac
if id "$user" >/dev/null 2>&1 && [ "$(id -u "$user")" -lt 1000 ]; then
  echo "AMATERASU_USER $user is a system account" >&2
  exit 1
fi

if ! id "$user" >/dev/null 2>&1; then
  if id player >/dev/null 2>&1; then
    # An image built around "player" keeps its files under the new name
    usermod -l "$user" -d "/home/$user" -m player
    groupmod -n "$user" player
  else
    useradd -m -s /bin/bash "$user"
  fi
fi

case "${AMATERASU_PASSWORD:-}" in
  *"
"*) echo "AMATERASU_PASSWORD may not hold a line break" >&2; exit 1 ;;
esac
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
