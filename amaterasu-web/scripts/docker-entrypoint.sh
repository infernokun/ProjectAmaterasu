#!/bin/sh
#docker-entrypoint.sh
LOCAL_CONFIG_FILE="/usr/share/nginx/html/assets/environment/app.config.json"
PRODUCTION_CONFIG_FILE="/usr/share/nginx/html/assets/environment/app.config.production.json"

# Ensure the production config file exists
if [ ! -f "$PRODUCTION_CONFIG_FILE" ]; then
  echo "ERROR: Production config file $PRODUCTION_CONFIG_FILE not found!"
  exit 1
fi

# Replace placeholders in production config with environment variables
envsubst < "$PRODUCTION_CONFIG_FILE" > "$LOCAL_CONFIG_FILE"

# Who may set X-Forwarded-For: a proxy on this host (Caddy, profile tls), which reaches nginx from the
# container's default gateway, and TRUSTED_PROXIES (comma-separated addresses or CIDRs) for a reverse
# proxy on another machine. Everyone else's header is ignored.
REAL_IP_FILE="/etc/nginx/real-ip.conf"
GATEWAY=$(ip route 2>/dev/null | awk '/^default/ {print $3; exit}')
{
  echo "set_real_ip_from 127.0.0.1;"
  for proxy in $GATEWAY $(echo "${TRUSTED_PROXIES:-}" | tr ',' ' '); do
    case "$proxy" in
      *[!0-9a-fA-F.:/]*) echo "ignoring TRUSTED_PROXIES entry '$proxy'" >&2 ;;
      *) echo "set_real_ip_from $proxy;" ;;
    esac
  done
} > "$REAL_IP_FILE"

# Start Nginx
exec nginx -g "daemon off;"
