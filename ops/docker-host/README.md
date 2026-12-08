# Docker lab servers

When the lab laptops can't run Proxmox, they run Linux with Docker and the Amaterasu Docker host agent ([`amaterasu-docker-agent`](../../amaterasu-docker-agent/README.md)). The app on the admin laptop talks only to the agent, which runs each lab copy as a Compose project and publishes its bastion's SSH port to the players. Nothing on a lab laptop ever pulls an image or reaches the internet.

These systems are supported, each with its own package set in the bundle (`fetch-packages.sh --list`):

| System | Keys | Init | Network |
| ------ | ---- | ---- | ------- |
| Ubuntu 26.04 / 24.04 LTS, and its flavours (Kubuntu, Xubuntu, Ubuntu Server) | `ubuntu-26.04`, `ubuntu-24.04` | systemd | NetworkManager on desktops, netplan on Server |
| Debian 13 / 12 | `debian-13`, `debian-12` | systemd | ifupdown, or NetworkManager with a desktop |
| Fedora 45 / 44 | `fedora-45`, `fedora-44` | systemd | NetworkManager |
| RHEL, Rocky Linux, AlmaLinux 10 / 9 | `el-10`, `el-9` | systemd | NetworkManager |
| Alpine 3.24 / 3.23 | `alpine-3.24`, `alpine-3.23` | OpenRC | ifupdown-ng (needs `iproute2`, which the bundle has) |

The event plan uses Kubuntu 26.04: a desktop for whoever sits at the laptop, about 1 to 1.5 GB of RAM more than Ubuntu Server. Ubuntu, Debian and Fedora derivatives get their parent's packages: `setup-host.sh` reads `ID_LIKE` and `UBUNTU_CODENAME` from `/etc/os-release`, and `--os KEY` overrides it.

The web app has the same guide, step by step with every file to copy or download, under Admin › Servers › How to add a server. It works offline. The files live once, in [`amaterasu-web/src/assets/server-setup/docker`](../../amaterasu-web/src/assets/server-setup/docker), so the app can serve them. `make-bundle.sh --lab-server` puts them in the bundle's `lab-server/setup/`, and `setup-host.sh` installs them from there:

| File | What it is |
| ---- | ---------- |
| `fetch-packages.sh` | Run at home: downloads Docker Engine, containerd and the compose plugin for one release (amd64), with their dependencies, as a small apt, dnf or apk repository with `SHA256SUMS` |
| `setup-host.sh` | Run on each lab laptop, offline: installs everything from the event bundle and starts the agent |
| `daemon.json`, `amaterasu-logind.conf` | Docker settings; lid and sleep settings |
| `compose.yml`, `agent.env` | The agent service in `/opt/amaterasu-agent`, and its `.env` |
| `amaterasu-firewall.sh`, `amaterasu-firewall.service`, `amaterasu-firewall.openrc` | The firewall rules, applied whenever Docker starts (systemd, or OpenRC on Alpine) |
| `interfaces.example`, `netplan.example.yaml` | The two networks on one cable, for ifupdown (Debian, Alpine) and netplan (Ubuntu Server); the web guide has the NetworkManager commands |

## Networks

Each lab laptop has one cable that carries both event networks: management untagged (VLAN 10) and players tagged (VLAN 20).

| Network | Laptops | Who is on it |
| ------- | ------- | ------------ |
| Management `192.168.10.0/24` | lab-1 to lab-4 on `192.168.10.11` to `.14` | The admin laptop (`192.168.10.10`) and the lab servers. No players |
| Players `192.168.20.0/24` (Wi-Fi) | lab-1 to lab-4 on `192.168.20.11` to `.14` | Players reach the lab bastions here |

Docker's own networks must stay out of both ranges, on every machine that runs Docker (lab laptops and the admin laptop): `setup-host.sh` sets `default-address-pools` to `10.200.0.0/16` in /24s.

## At home: build the bundle

The lab server parts go into the same bundle as the app, with `--lab-server` (see [the event README](../event/README.md)). Run it from a checkout that has `amaterasu-docker-agent/` and `amaterasu-labs/`:

```bash
ops/event/make-bundle.sh 1a2b3c4 --lab-server --host-os ubuntu-26.04 --out /media/$USER/USBSTICK
```

`--host-os` takes one key or several (`ubuntu-26.04,el-10`); the default is `ubuntu-26.04`. On top of the usual bundle, this adds a `lab-server/` folder with:

- `packages/<key>/`: the Docker packages for each system from `fetch-packages.sh` (Docker Engine, containerd, the compose plugin and what they need beyond a minimal install, such as iptables and nftables), as a local repository with `VERSIONS` and `SHA256SUMS`. They are resolved in that release's container image, as it comes. On dnf systems the set adds `iptables-nft`, and on Alpine `iproute2`.
- `agent-image.tar` and `agent-image.txt`: the agent image, `amaterasu-docker-agent:<sha>`, built from the checkout.
- `lab-images.tar`: every image the demo labs use, from `amaterasu-labs/make-images.sh --save`.
- `setup/`: the files above.

`setup-host.sh` is also copied next to the bundle. `--dry-run` lists all of it. To fetch only the packages, run `amaterasu-web/src/assets/server-setup/docker/fetch-packages.sh --os KEY --out DIR`. On apt and dnf, `DOCKER_VERSION` pins the Docker version in that package manager's format (`5:29.10.1-1~ubuntu.26.04~resolute`, `3:29.10.1-1.el10`); by default you get the newest. Alpine gets the docker of its own community repository.

Copy these to the USB stick: `amaterasu-<sha>.tar.gz`, `amaterasu-<sha>.tar.gz.sha256` and `setup-host.sh`.

## On each lab laptop

1. Install the system (amd64), with an SSH server. Kubuntu has none by default: `sudo apt install openssh-server` while it still has internet. On Ubuntu Server, leave the `docker` snap unticked; Docker comes from the bundle. Set the clock before the event (there is no NTP offline).
2. Configure both networks, where `enp1s0` is the wired interface and lab-1's addresses are shown. There is no gateway, because there is no internet. With NetworkManager (Kubuntu and other desktops, Fedora, RHEL):

   ```bash
   sudo nmcli connection add type ethernet ifname enp1s0 con-name amaterasu-mgmt connection.autoconnect-priority 100 \
     ipv4.method manual ipv4.addresses 192.168.10.11/24 ipv6.method disabled
   sudo nmcli connection add type vlan dev enp1s0 id 20 ifname enp1s0.20 con-name amaterasu-players \
     ipv4.method manual ipv4.addresses 192.168.20.11/24 ipv6.method disabled
   sudo nmcli radio wifi off
   sudo nmcli connection up amaterasu-mgmt && sudo nmcli connection up amaterasu-players
   ```

   On Ubuntu Server, `netplan.example.yaml` goes to `/etc/netplan/60-amaterasu.yaml` (mode 600), then `sudo netplan apply`. On Debian without a desktop and on Alpine, `interfaces.example` goes to `/etc/network/interfaces`; ifupdown makes the VLAN interface from the `.20` in its name. Alpine's BusyBox `ip` cannot make VLANs, so install `iproute2` first (the web guide shows how, from the bundle). Check with `ip -br addr`.
3. Copy the three files from the stick, check them and run the setup (as root on Alpine):

   ```bash
   sha256sum -c amaterasu-1a2b3c4.tar.gz.sha256
   sudo sh setup-host.sh amaterasu-1a2b3c4.tar.gz --management-address 192.168.10.11 --player-address 192.168.20.11
   ```

`setup-host.sh` takes these steps:
- Picks the package set for this system from `/etc/os-release`, and stops if the bundle has none for it.
- Unpacks `lab-server/` into `/opt/amaterasu-lab-server` and checks every package against `SHA256SUMS`.
- Installs Docker with apt, dnf or apk, using only the bundle's packages as a source, so it never reaches for the network. Packages the laptop already has are kept.
- Makes sure `iptables` is the nftables one, as in the agent's image, so Docker's rules and the agent's land in the same tables. Fedora can otherwise end up on `iptables-legacy`.
- Writes `/etc/docker/daemon.json` (an existing, different one is kept as `daemon.json.before-amaterasu.<time>`), then restarts Docker if it changed:

  ```json
  {
    "default-address-pools": [{"base": "10.200.0.0/16", "size": 24}],
    "ip": "127.0.0.1",
    "log-driver": "json-file",
    "log-opts": {"max-size": "10m", "max-file": "3"},
    "live-restore": true
  }
  ```

  `ip` makes a port published without an address listen on loopback only. The agent always names the player address. `live-restore` keeps the labs running while Docker restarts.
- Keeps the laptop awake: the lid switch is ignored (`/etc/systemd/logind.conf.d/amaterasu.conf`), and sleep, suspend and hibernate are masked, which also stops KDE Plasma from suspending. On Alpine, nothing suspends on the lid unless elogind (which gets the same file) or an acpid rule says so; it warns about acpid lid rules.
- Loads the agent and lab images.
- Starts the agent from `/opt/amaterasu-agent` (`compose.yml`, and a `.env` with this laptop's addresses and the agent image's tag; host networking, `restart: unless-stopped`). It listens on `https://<management address>:8443` and publishes bastions on the player address, from ports 22000 to 22999 (`--bastion-ports` to change). Its certificate, key and token are generated on the first start in `/etc/amaterasu-agent` (mode 700). Lab copies live in `/var/lib/amaterasu-agent`.
- Adds the firewall rules below: `/usr/local/sbin/amaterasu-firewall` with its interfaces in `/etc/default/amaterasu-firewall`, run by `amaterasu-firewall.service` (or the OpenRC service `amaterasu-firewall` on Alpine) whenever Docker starts. If firewalld is running (Fedora, RHEL), it opens 8443/tcp in the management interface's zone; if ufw is active (Ubuntu), it allows 8443/tcp in on the management interface. `--no-firewall` skips all of it.

It prints where the token is; it never prints the token itself. Running it again, for example with a newer bundle, is safe: it upgrades Docker from the bundle's packages, loads the new images and restarts the agent on the new image. Lab copies keep running.

`--dry-run` prints every step and file without changing anything.

## Add the server in the app

In Admin, Servers, add each laptop as a Docker agent server: name (e.g. `lab-1`), address `192.168.10.11`, port `8443`, and the token from

```bash
sudo cat /etc/amaterasu-agent/token
```

The agent's certificate is self-signed. Its SHA-256 fingerprint is in `docker logs amaterasu-agent-agent-1 | grep fingerprint` and in `GET /v1/health`. Then create the demo labs on it with `amaterasu-populate/docker_labs.py --server lab-1` (see [`amaterasu-labs`](../../amaterasu-labs/README.md)).

To check a laptop: `docker ps` shows `amaterasu-agent-agent-1` as healthy, `sudo iptables -S DOCKER-USER` lists the rules below, and `docker images 'amaterasu-labs/*'` lists the lab images. From the admin laptop, `curl -k https://192.168.10.11:8443/healthz` answers `{"status": "ok"}`.

## Firewall

| Port | Address | For |
| ---- | ------- | --- |
| 8443 tcp | 192.168.10.11, management interface only | The agent; only the admin laptop needs it |
| 22000-22999 tcp | 192.168.20.11, player interface only | Lab bastions |
| 22 tcp | 192.168.10.11 | SSH for organizers (optional) |

The agent binds the management address and publishes bastions on the player address, but Linux accepts a packet for any of its own addresses on any interface. A player could therefore send a packet for `192.168.10.11` over the Wi-Fi. Ports Docker publishes also skip ufw, because Docker adds its own rules ahead of it. So `setup-host.sh` installs `amaterasu-firewall.sh` as `/usr/local/sbin/amaterasu-firewall`, which inserts these rules (idempotent):

```bash
# Bastion ports: only from the player interface (Docker-published, so DOCKER-USER)
iptables -I DOCKER-USER -p tcp -m conntrack --ctstate NEW -m conntrack --ctorigdstport 22000:22999 ! -i enp1s0.20 -j DROP
# Containers cannot open connections out of Docker (the management network, other hosts)
iptables -I DOCKER-USER -i docker0 ! -o docker0 -m conntrack --ctstate NEW -j DROP
iptables -I DOCKER-USER -i br+ ! -o br+ -m conntrack --ctstate NEW -j DROP
# The agent (host networking, so INPUT): only from the management interface, or the laptop itself
iptables -I INPUT -p tcp --dport 8443 ! -i enp1s0 -m addrtype ! --src-type LOCAL -j DROP
# Containers cannot reach the laptop's own services: the agent, sshd
iptables -I INPUT -i docker0 -m conntrack --ctstate NEW -j DROP
iptables -I INPUT -i br+ -m conntrack --ctstate NEW -j DROP
```

The agent already gives bastions an access network that cannot route out (masquerading off), and adds its own rules for the bridges of the labs it runs (`-i amlab+`, see [Isolation](../../amaterasu-docker-agent/API.md#isolation)): lab containers open no connections to the laptop itself or out of their bridges. These rules are the second layer, and cover what the agent does not: which interface may reach the agent's port and the bastion ports, and every other Docker bridge.

To also close everything else on the laptop with ufw (the rules above still apply, since Docker's chains run first):

```bash
sudo ufw default deny incoming
sudo ufw allow in on enp1s0 from 192.168.10.0/24 to 192.168.10.11 port 8443 proto tcp
sudo ufw allow in on enp1s0 from 192.168.10.0/24 to 192.168.10.11 port 22 proto tcp
sudo ufw enable
```

ufw is not in the bundle; install it before going offline if you want it. On Fedora and RHEL, firewalld is on by default and plays that role: Docker adds its own `docker` zone for published ports, so the bastions pass, and `setup-host.sh` opens the agent's port.
