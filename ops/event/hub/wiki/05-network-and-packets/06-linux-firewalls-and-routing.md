# Firewalls and Routing on a Linux Gateway

Reach for this when a Linux host routes traffic between networks or filters it, and a question asks what is
allowed, which rule matched, where traffic is redirected, or whether the box forwards at all. Reading rules
needs root: prefix the commands with `sudo` if you are not root.

## Which tool is in use

| Check | Command |
| --- | --- |
| iptables rules present | `iptables -S \| head` |
| nftables rules present | `nft list ruleset \| head` |
| iptables backend | `iptables -V` (`nf_tables` or `legacy`) |
| Saved rule files | `ls /etc/iptables/ /etc/nftables.conf /etc/sysconfig/iptables 2>/dev/null` |
| ufw front end | `ufw status verbose` |
| firewalld front end | `firewall-cmd --list-all` |

Modern iptables (`iptables-nft`) writes nftables rules underneath, so a rule can show in both listings. Read the
one the admin used; check the saved files to see which.

## Forwarding: does the box route at all

```bash
sysctl net.ipv4.ip_forward          # 1 = forwards packets between interfaces, 0 = does not
cat /proc/sys/net/ipv4/ip_forward
grep -r ip_forward /etc/sysctl.conf /etc/sysctl.d/ 2>/dev/null   # set permanently where
ip route                             # which networks it knows
```

A gateway needs `ip_forward = 1` and FORWARD rules that allow the traffic. Return traffic usually passes because
of a `RELATED,ESTABLISHED` rule.

## iptables: read the rules

| Goal | Command |
| --- | --- |
| Filter table, numeric, with counters and rule numbers | `iptables -L -n -v --line-numbers` |
| One chain | `iptables -L FORWARD -n -v --line-numbers` |
| Rules as the commands that created them | `iptables -S` |
| One chain as commands | `iptables -S FORWARD` |
| NAT table (port forwards, masquerade) | `iptables -t nat -L -n -v --line-numbers` |
| NAT as commands | `iptables -t nat -S` |
| Mangle and raw tables | `iptables -t mangle -S`, `iptables -t raw -S` |
| Everything, saveable | `iptables-save` |
| IPv6 | `ip6tables -S` |

`-n` matters: without it, iptables tries reverse DNS on every address and can hang.

```text
Chain FORWARD (policy DROP 12 packets, 720 bytes)
num   pkts bytes target     prot opt in     out     source         destination
1     1840  110K ACCEPT     all  --  *      *       0.0.0.0/0      0.0.0.0/0     ctstate RELATED,ESTABLISHED
2       14   840 ACCEPT     tcp  --  eth1   eth2    10.0.1.0/24    10.0.2.30     tcp dpt:443
3        3   180 DROP       tcp  --  eth1   eth2    10.0.1.0/24    10.0.2.0/24   tcp dpt:22
```

| Column | Meaning |
| --- | --- |
| `num` | Rule position: rules are checked top to bottom |
| `pkts`, `bytes` | How many packets and bytes have matched this rule since the counters were reset |
| `target` | What happens: `ACCEPT`, `DROP`, `REJECT`, `LOG`, `DNAT`, `SNAT`, `MASQUERADE`, or a user chain |
| `in`, `out` | Interface the packet arrived on / will leave through; `*` = any |
| `source`, `destination` | Addresses or networks |
| extra text | Ports (`dpt:` destination, `spt:` source), states, comments |
| `policy` | What happens to packets that match no rule |

## Which rule matches a packet

Walk the chain in order; the first rule whose conditions all match decides (except `LOG`, which records and
continues, and jumps to user chains, which return if nothing in them decides).

1. Pick the chain: `INPUT` for traffic to the box itself, `OUTPUT` for traffic from it, `FORWARD` for traffic
   passing through.
2. For each rule: protocol, `in`/`out` interface, source, destination, ports, state. All must match.
3. No rule matched: the chain's policy applies.

Use the counters to confirm. Reset, make the connection, look again:

```bash
iptables -Z FORWARD                           # zero the counters (changes state: only on your own lab box)
nc -zv 10.0.2.30 443                          # from the client side
iptables -L FORWARD -n -v --line-numbers      # the rule whose pkts went up is the one that matched
```

Without resetting, compare two listings taken before and after: `watch -n1 'iptables -L FORWARD -n -v'`.

## Port forwards and NAT

```text
-A PREROUTING -i eth0 -p tcp --dport 8443 -j DNAT --to-destination 10.0.2.30:443
-A POSTROUTING -o eth0 -s 10.0.1.0/24 -j MASQUERADE
```

| Rule | Meaning |
| --- | --- |
| `DNAT` in `PREROUTING` | Traffic arriving on a port is redirected to another host and port |
| `REDIRECT` in `PREROUTING` | Redirected to a port on this box |
| `SNAT` / `MASQUERADE` in `POSTROUTING` | Source address rewritten to the gateway's (outbound sharing) |

A DNAT rule also needs a FORWARD rule that accepts the rewritten destination.

## nftables

```bash
nft list ruleset              # everything
nft -a list ruleset           # with rule handles (needed to delete or insert by position)
nft list tables
nft list table inet filter
nft list chain inet filter forward
```

```text
table inet filter {
	chain forward {
		type filter hook forward priority filter; policy drop;
		ct state established,related accept # handle 4
		iifname "eth1" oifname "eth2" ip daddr 10.0.2.30 tcp dport 443 counter packets 14 bytes 840 accept # handle 5
		iifname "eth1" ip saddr 10.0.1.0/24 tcp dport 22 counter packets 3 bytes 180 drop # handle 6
	}
}
```

| nft text | Meaning |
| --- | --- |
| `hook forward` / `hook input` / `hook output` | Which traffic the chain sees (same as the iptables chains) |
| `policy drop` | Default when no rule decides |
| `iifname` / `oifname` | Input / output interface |
| `ip saddr` / `ip daddr` | Source / destination address |
| `tcp dport` / `tcp sport` | Destination / source port |
| `{ 22, 80, 443 }` | A set: matches any element |
| `counter packets N bytes M` | Counters, only on rules that have `counter` |
| `# handle N` | Rule ID shown with `-a` |
| `dnat to 10.0.2.30:443` | Port forward (in a `nat` table, `prerouting` hook) |
| `masquerade` | Source NAT (`postrouting` hook) |
| `jump name` / `goto name` | Continue in another chain |

Chains with the same hook in different tables all run, in order of `priority` (lower number first). A packet must
be accepted by every one of them.

## Firewall front ends

```bash
ufw status numbered                 # ufw rules with numbers
cat /etc/ufw/user.rules             # what ufw generated
firewall-cmd --get-active-zones     # firewalld
firewall-cmd --zone=public --list-all
```

## Log lines from a firewall

`LOG` rules (iptables) and `log` statements (nftables) write to the kernel log:

```text
Dec 10 10:00:01 gw01 kernel: FW-DROP IN=eth1 OUT=eth2 SRC=10.0.1.5 DST=10.0.2.30 LEN=60 PROTO=TCP SPT=50000 DPT=22 SYN
```

```bash
grep 'DPT=' /var/log/kern.log | grep -oE 'SRC=[^ ]+ DST=[^ ]+' | sort | uniq -c | sort -rn | head
journalctl -k | grep 'DPT='
dmesg | grep 'DPT='
```

The text before `IN=` is the prefix set in the rule (`--log-prefix`), which tells you which rule logged it.
