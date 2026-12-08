#!/bin/sh
# Firewall rules for an Amaterasu Docker lab server, at /usr/local/sbin/amaterasu-firewall.
# Settings come from /etc/default/amaterasu-firewall:
#   MGMT_IF=enp1s0  PLAYER_IF=enp1s0.20  AGENT_PORT=8443  BASTION_PORTS=22000-22999
# Bastion ports answer only on the player interface, the agent only on the management interface,
# containers cannot open connections out of Docker, and containers cannot reach the server's own
# services (the agent, sshd). Safe to run again: a rule already there is not added twice.
set -eu
# shellcheck source=/dev/null
[ -f /etc/default/amaterasu-firewall ] && . /etc/default/amaterasu-firewall
: "${MGMT_IF:?set MGMT_IF in /etc/default/amaterasu-firewall}"
: "${PLAYER_IF:?set PLAYER_IF in /etc/default/amaterasu-firewall}"
AGENT_PORT=${AGENT_PORT:-8443}
BASTION_PORTS=${BASTION_PORTS:-22000-22999}
range=$(echo "$BASTION_PORTS" | tr - :)

add() { iptables -C "$@" 2>/dev/null || iptables -I "$@"; }
# Docker-published ports skip ufw and INPUT, so they are filtered in DOCKER-USER
add DOCKER-USER -p tcp -m conntrack --ctstate NEW -m conntrack --ctorigdstport "$range" ! -i "$PLAYER_IF" -j DROP
add DOCKER-USER -i docker0 ! -o docker0 -m conntrack --ctstate NEW -j DROP
add DOCKER-USER -i br+ ! -o br+ -m conntrack --ctstate NEW -j DROP
# The agent uses host networking, so INPUT; the server itself (its health check) is let through
add INPUT -p tcp --dport "$AGENT_PORT" ! -i "$MGMT_IF" -m addrtype ! --src-type LOCAL -j DROP
add INPUT -i docker0 -m conntrack --ctstate NEW -j DROP
add INPUT -i br+ -m conntrack --ctstate NEW -j DROP
