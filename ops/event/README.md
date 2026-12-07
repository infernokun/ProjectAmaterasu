# Running Amaterasu at an event

These scripts install and upgrade Amaterasu on one admin laptop (Debian 13 with Docker) without the home GitLab or its registry, with or without internet. The examples assume the laptop is `192.168.20.10` on the player Wi-Fi and `192.168.10.10` on the management network that reaches the Proxmox hosts.

| File | What it is |
| ---- | ---------- |
| `amaterasu.sh` | `install`, `upgrade`, `status`, `backup-now`, `tls-root` |
| `make-bundle.sh` | Builds `amaterasu-<tag>.tar.gz`: the images, compose file, `.env.example` and these scripts, for an offline install |
| `Caddyfile` | The HTTPS proxy of the `tls` profile |

The laptop needs Docker Engine with the compose plugin, and `openssl`. Install them before going offline. The app lives in `~/amaterasu` (`--dir` to change it): `.env`, `backups/`, `deploys.log` and a copy of the compose file and these scripts.

## Release images

Pushing a tag `v*` runs the **Release images** workflow, which builds the rest, web and Proxmox mock images and pushes them to `ghcr.io/infernokun/amaterasu-<image>:<tag>`. It can also be run by hand on an existing tag. GitHub makes a new package private: once, set each package's visibility to public (Packages, Package settings), or `docker login ghcr.io` on the laptop with a token that has `read:packages`.

```bash
git tag v1.0.0 && git push origin v1.0.0
```

## First install, online

From a checkout of the tag:

```bash
ops/event/amaterasu.sh install v1.0.0 --address 192.168.20.10 --admin-address 192.168.10.10 --hostname ctf.internal --tls --dns
```

## First install, offline

On any machine with internet and Docker, from a checkout:

```bash
ops/event/make-bundle.sh v1.0.0            # --dry-run lists what goes in, --no-pull uses local images
```

Copy `amaterasu-v1.0.0.tar.gz` to the laptop (USB stick), then:

```bash
tar xzf amaterasu-v1.0.0.tar.gz
amaterasu-v1.0.0/ops/event/amaterasu.sh install --address 192.168.20.10 --admin-address 192.168.10.10 --hostname ctf.internal --tls --dns
```

The bundle has every image of every profile (except the Proxmox mock), so `tls` and `dns` can be turned on later without internet.

`install` loads the bundle's images (or pulls them), creates `.env` from `.env.example` with a generated `POSTGRES_PASSWORD`, `REDIS_PASSWORD` and `ENCRYPTION_KEY` (mode 600, never printed), points `REGISTRY`/`NAMESPACE`/`TAG` at the ghcr images, starts everything and waits until the API and web are healthy. An existing `.env` is kept as it is. `--address`, `--admin-address`, `--hostname`, `--tls` and `--dns` only fill in a new `.env`; change them later in `.env` and run `docker compose up -d` in `~/amaterasu`.

**Admin password.** Sign in as `amaterasu_admin`. `ADMIN_PASSWORD` is left blank, so the API generates a password on the first start and logs it once:

```bash
docker compose --project-directory ~/amaterasu logs amaterasu-rest | grep "generated password"
```

## Upgrade

Online, from a checkout of the new tag: `ops/event/amaterasu.sh upgrade v1.0.1`. Offline, make a bundle of the new tag, then on the laptop `tar xzf amaterasu-v1.0.1.tar.gz && amaterasu-v1.0.1/ops/event/amaterasu.sh upgrade`.

It takes the same care as the LAN deploy (`ci/deploy.sh`):

1. Loads or pulls the new images first.
2. Waits while a lab is starting (an open lab action, or a VM whose guest agent has not answered), up to `LAB_WAIT_SECONDS` (900). `SKIP_LAB_CHECK=true` skips it.
3. Dumps the database to `backups/amaterasu-before-<tag>.dump` and checks it with `pg_restore -l`. No dump, no upgrade.
4. Copies in the new compose file and scripts, sets `TAG` in `.env`, runs `docker compose up -d`, appends to `deploys.log` and waits for every service to be healthy.

To roll back: set `TAG` back in `.env`, `docker compose up -d`, and restore the dump if the API changed the schema. `amaterasu.sh status` shows the tag, containers, newest dumps and last upgrades; `amaterasu.sh backup-now` takes a dump on demand.

## HTTPS: the `tls` profile

The web container serves plain HTTP. Over plain HTTP the app works, but the browser blocks clipboard copy buttons and the refresh cookie is not marked Secure, so use HTTPS at an event.

`--tls` (or `tls` in `COMPOSE_PROFILES`) runs Caddy on ports 443 and 80 of every interface, with certificates from its own CA for each address and name in `TLS_SITES` (`192.168.20.10, 192.168.10.10, ctf.internal`); HTTP redirects to HTTPS. Caddy uses the host network so a browser that connects by IP gets the certificate for the address it used. It proxies to the web container on `127.0.0.1:WEB_PORT` (8764; it can't be 80 with `tls`) and sends `X-Forwarded-Proto: https`, which nginx passes on, so the API marks the refresh cookie Secure.

Players will see a certificate warning unless their browser trusts Caddy's root. Copy it out with:

```bash
~/amaterasu/ops/event/amaterasu.sh tls-root    # writes ~/amaterasu/amaterasu-root.crt and prints its fingerprint
```

It lives in the `amaterasu-tls` volume at `/data/caddy/pki/authorities/local/root.crt`, is valid for 10 years and survives restarts and upgrades (not `docker compose down -v`), so install it on the event's Kali laptops once:

```bash
sudo cp amaterasu-root.crt /usr/local/share/ca-certificates/ && sudo update-ca-certificates
```

Firefox keeps its own list: import the file under Settings, Privacy & Security, Certificates, View Certificates, Authorities, or list it in `/etc/firefox/policies/policies.json` as `{"policies": {"Certificates": {"Install": ["/usr/local/share/ca-certificates/amaterasu-root.crt"]}}}`.

## Event DNS: the `dns` profile

`--dns` (or `dns` in `COMPOSE_PROFILES`) runs dnsmasq so players can type a name instead of an address:

| Variable | Example | |
| -------- | ------- | - |
| `EVENT_HOSTNAME` / `EVENT_ADDRESS` | `ctf.internal` / `192.168.20.10` | The name and the address it answers |
| `DNS_UPSTREAM` | `192.168.20.1` | Where every other query goes (the router) |
| `DNS_BIND` | `192.168.20.10` | The only address port 53 is published on |

It also answers NXDOMAIN for `use-application-dns.net`, which tells Firefox not to turn on DNS over HTTPS by itself (DoH would skip this server). Port 53 is published on `DNS_BIND` only, so it doesn't clash with systemd-resolved on `127.0.0.53`; never set it to `0.0.0.0`. Players only use it if the Wi-Fi router's DHCP hands out `192.168.20.10` as the DNS server.

## Firewall

| Port | Address | For |
| ---- | ------- | --- |
| 80, 443 tcp | 192.168.20.10 and 192.168.10.10 | Web (80 only redirects with `tls`) |
| 53 udp and tcp | 192.168.20.10 | Event DNS |
| 22 tcp | 192.168.10.10 only | SSH for organizers |

For example, with ufw:

```bash
sudo ufw default deny incoming
sudo ufw allow proto tcp to 192.168.20.10 port 80,443
sudo ufw allow proto tcp to 192.168.10.10 port 80,443
sudo ufw allow proto udp to 192.168.20.10 port 53
sudo ufw allow proto tcp to 192.168.20.10 port 53
sudo ufw allow proto tcp from 192.168.10.0/24 to 192.168.10.10 port 22
sudo ufw enable
```

Caddy runs on the host network, so these rules apply to it. Ports Docker publishes (the web container's `WEB_PORT`, DNS) skip ufw: Docker adds its own rules ahead of it. To stop players reaching the web container's plain HTTP port directly with `tls`, drop it in Docker's own chain, e.g. `sudo iptables -I DOCKER-USER -i wlan0 -p tcp -m conntrack --ctorigdstport 8764 -j DROP` (`wlan0` being the player interface). The API itself is published on loopback only.
