# Docker lab servers

When the lab laptops can't run Proxmox, they run Debian 13 with Docker and the Amaterasu Docker host agent ([`amaterasu-docker-agent`](../../amaterasu-docker-agent/README.md)). The app on the admin laptop talks only to the agent, which runs each lab copy as a Compose project and publishes its bastion's SSH port to the players. Nothing on a lab laptop ever pulls an image or reaches the internet.

The web app has the same guide, step by step with every file to copy or download, under Admin › Servers › How to add a server. It works offline. The files live once, in [`amaterasu-web/src/assets/server-setup/docker`](../../amaterasu-web/src/assets/server-setup/docker), so the app can serve them. `make-bundle.sh --lab-server` puts them in the bundle's `lab-server/setup/`, and `setup-host.sh` installs them from there:

| File | What it is |
| ---- | ---------- |
| `fetch-packages.sh` | Run at home: downloads Docker Engine, containerd and the compose plugin for Debian 13 amd64, with their dependencies, as a small apt repository with `SHA256SUMS` |
| `setup-host.sh` | Run on each lab laptop, offline: installs everything from the event bundle and starts the agent |
| `daemon.json`, `amaterasu-logind.conf` | Docker settings; lid and sleep settings |
| `compose.yml`, `agent.env` | The agent service in `/opt/amaterasu-agent`, and its `.env` |
| `amaterasu-firewall.sh`, `amaterasu-firewall.service` | The firewall rules, applied whenever Docker starts |
| `interfaces.example` | The two networks on one cable, for ifupdown |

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
ops/event/make-bundle.sh 1a2b3c4 --lab-server --out /media/$USER/USBSTICK
```

On top of the usual bundle, this adds a `lab-server/` folder with:

- `debs/`: the Docker packages for Debian 13 from `fetch-packages.sh` (Docker Engine, containerd, compose plugin and what they need beyond a minimal Debian 13: iptables, nftables and their libraries), with `Packages`, `VERSIONS` and `SHA256SUMS`.
- `agent-image.tar` and `agent-image.txt`: the agent image, `amaterasu-docker-agent:<sha>`, built from the checkout.
- `lab-images.tar`: every image the demo labs use, from `amaterasu-labs/make-images.sh --save`.
- `setup/`: the files above.

`setup-host.sh` is also copied next to the bundle. `--dry-run` lists all of it. To fetch only the packages, run `amaterasu-web/src/assets/server-setup/docker/fetch-packages.sh --out DIR`. `DOCKER_VERSION=5:29.10.1-1~debian.13~trixie` pins the Docker version; by default you get the newest.

Copy these to the USB stick: `amaterasu-<sha>.tar.gz`, `amaterasu-<sha>.tar.gz.sha256` and `setup-host.sh`.

## On each lab laptop

1. Install Debian 13 amd64. A minimal install with the SSH server is enough. Set the clock before the event (there is no NTP offline).
2. Configure both networks. With ifupdown (`/etc/network/interfaces`), where `enp1s0` is the wired interface and lab-1's addresses are shown. ifupdown makes the VLAN interface from its name:

   ```
   auto enp1s0
   iface enp1s0 inet static
       address 192.168.10.11/24

   auto enp1s0.20
   iface enp1s0.20 inet static
       address 192.168.20.11/24
   ```

   Then `sudo systemctl restart networking`, and check with `ip -br addr`. There is no gateway, because there is no internet.
3. Copy the three files from the stick, check them and run the setup:

   ```bash
   sha256sum -c amaterasu-1a2b3c4.tar.gz.sha256
   sudo bash setup-host.sh amaterasu-1a2b3c4.tar.gz --management-address 192.168.10.11 --player-address 192.168.20.11
   ```

`setup-host.sh` takes these steps:
- Unpacks `lab-server/` into `/opt/amaterasu-lab-server` and checks every package against `SHA256SUMS`.
- Installs Docker with apt, using only the bundle's packages as a source, so it never reaches for the network. Packages the laptop already has are kept.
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
- Keeps the laptop awake: the lid switch is ignored (`/etc/systemd/logind.conf.d/amaterasu.conf`), and sleep, suspend and hibernate are masked.
- Loads the agent and lab images.
- Starts the agent from `/opt/amaterasu-agent` (`compose.yml`, and a `.env` with this laptop's addresses and the agent image's tag; host networking, `restart: unless-stopped`). It listens on `https://<management address>:8443` and publishes bastions on the player address, from ports 22000 to 22999 (`--bastion-ports` to change). Its certificate, key and token are generated on the first start in `/etc/amaterasu-agent` (mode 700). Lab copies live in `/var/lib/amaterasu-agent`.
- Adds the firewall rules below: `/usr/local/sbin/amaterasu-firewall` with its interfaces in `/etc/default/amaterasu-firewall`, run by `amaterasu-firewall.service` whenever Docker starts. `--no-firewall` skips them.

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

ufw is not in the bundle; install it before going offline if you want it.
