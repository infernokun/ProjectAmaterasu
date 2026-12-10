#!/bin/sh
# Installs or upgrades the agent on a Security Onion node. Run as root from the unpacked package:
#   sh install.sh --listen 192.168.10.15 --allow 192.168.10.10 [--port 9443] [--role standalone]
# --allow opens the port to the Amaterasu server in Security Onion's firewall (its own config, so it stays). The
# agent owns customhostgroup0 and customportgroup0 for this.
# Upgrades keep the token, certificate and datasets.
set -eu
umask 022

LISTEN= ALLOW= PORT=9443 ROLE=standalone
while [ $# -gt 0 ]; do
  case $1 in
    --listen) LISTEN=$2; shift 2 ;;
    --allow) ALLOW=$2; shift 2 ;;
    --port) PORT=$2; shift 2 ;;
    --role) ROLE=$2; shift 2 ;;
    *) echo "unknown option $1" >&2; exit 2 ;;
  esac
done
[ "$(id -u)" = 0 ] || { echo "run as root" >&2; exit 1; }
[ -n "$LISTEN" ] || { echo "--listen <this node's management address> is required" >&2; exit 2; }
command -v so-import-pcap >/dev/null || { echo "so-import-pcap not found: is this a Security Onion node?" >&2; exit 1; }
here=$(cd "$(dirname "$0")" && pwd)
APP=/opt/amaterasu-so-agent CONF=/etc/amaterasu-so-agent DATA=/var/lib/amaterasu-so-agent BASE=/opt/amaterasu-so

id amaterasu-so >/dev/null 2>&1 || useradd --system --no-create-home --home-dir "$DATA" --shell /sbin/nologin amaterasu-so

# The agent's code, root-owned so the service cannot change it
rm -rf "$APP.new"
mkdir -p "$APP.new/soagent"
cp "$here/main.py" "$here/package.json" "$APP.new/"
cp "$here"/soagent/*.py "$APP.new/soagent/"
rm -rf "$APP" && mv "$APP.new" "$APP"
install -m 0755 -o root -g root "$here/helper/amaterasu-so-helper" /usr/local/sbin/amaterasu-so-helper

install -d -m 0700 -o amaterasu-so -g amaterasu-so "$CONF" "$DATA"
install -d -m 0700 -o root -g root "$BASE"
{
  echo "AGENT_LISTEN=$LISTEN"
  echo "AGENT_PORT=$PORT"
  [ -f "$here/deploy/revision" ] && cat "$here/deploy/revision"
} > "$CONF/agent.env"
chown amaterasu-so:amaterasu-so "$CONF/agent.env" && chmod 0600 "$CONF/agent.env"

# The agent may run the helper as root, and nothing else. zz- sorts after Security Onion's own sudoers files.
printf 'amaterasu-so ALL=(root) NOPASSWD: /usr/local/sbin/amaterasu-so-helper\n' > /etc/sudoers.d/zz-amaterasu-so-agent
chmod 0440 /etc/sudoers.d/zz-amaterasu-so-agent
visudo -cq -f /etc/sudoers.d/zz-amaterasu-so-agent

if [ -n "$ALLOW" ]; then
  python3 - "$ALLOW" "$PORT" "$ROLE" <<'PY'
import sys, yaml
allow, port, role = sys.argv[1], int(sys.argv[2]), sys.argv[3]
path = "/opt/so/saltstack/local/pillar/firewall/soc_firewall.sls"
try:
    data = yaml.safe_load(open(path)) or {}
except FileNotFoundError:
    data = {}
fw = data.setdefault("firewall", {})
# The agent owns these two groups: exactly the Amaterasu server and the agent's port
fw.setdefault("hostgroups", {})["customhostgroup0"] = [allow]
fw.setdefault("portgroups", {})["customportgroup0"] = {"tcp": [port], "udp": []}
group = (fw.setdefault("role", {}).setdefault(role, {}).setdefault("chain", {}).setdefault("INPUT", {})
         .setdefault("hostgroups", {}).setdefault("customhostgroup0", {}))
pg = group.setdefault("portgroups", [])
pg += [] if "customportgroup0" in pg else ["customportgroup0"]
open(path, "w").write(yaml.safe_dump(data, default_flow_style=False))
print(f"firewall: {allow} may reach tcp/{port} (customhostgroup0, customportgroup0)")
PY
  salt-call state.apply firewall queue=True -l quiet >/dev/null && echo "firewall applied"
fi

install -m 0644 "$here/deploy/amaterasu-so-agent.service" /etc/systemd/system/amaterasu-so-agent.service
systemctl daemon-reload
systemctl enable -q amaterasu-so-agent
systemctl restart amaterasu-so-agent
sleep 2
systemctl is-active -q amaterasu-so-agent || { journalctl -u amaterasu-so-agent -n 20 --no-pager; exit 1; }
echo "amaterasu-so-agent $(python3 -c 'import json; print(json.load(open("/opt/amaterasu-so-agent/package.json"))["version"])') running on https://$LISTEN:$PORT"
echo "API token: $CONF/token (give it to Amaterasu: Admin, Servers, Add server, Security Onion)"
journalctl -u amaterasu-so-agent -n 5 --no-pager | grep -o 'fingerprint .*' | tail -1
