# Running Amaterasu at an event

The event has no internet. Everything is built at home, carried in on a USB stick as one bundle of `docker save`d images, and loaded onto the admin laptop (Kubuntu 26.04 with Docker; any Linux that runs Docker works). Nothing on the laptop ever pulls an image. The examples assume the laptop is `192.168.20.10` on the player Wi-Fi and `192.168.10.10` on the management network that reaches the Proxmox hosts.

| File | What it is |
| ---- | ---------- |
| `make-bundle.sh` | Run at home: builds `amaterasu-<sha>.tar.gz`, its `.sha256` and a copy of `amaterasu.sh` |
| `amaterasu.sh` | Run on the laptop: `install`, `upgrade`, `status`, `backup-now`, `tls-root`, `reset-admin-password` |
| `Caddyfile` | The HTTPS proxy of the `tls` profile |

Lab servers that run Docker instead of Proxmox are set up from the same bundle, built with `--lab-server`. See [Docker lab servers](../docker-host/README.md).

Before going offline, the laptop needs Docker Engine with the compose plugin, and `openssl`. Keep Docker's own networks out of the event's management and player ranges, or a container network can take `192.168.10.0/24` or `192.168.20.0/24` and cut the laptop off from them. Put this in `/etc/docker/daemon.json` before the first `install`, then run `sudo systemctl restart docker`:

```json
{"default-address-pools": [{"base": "10.200.0.0/16", "size": 24}]}
``` The app lives in `~/amaterasu` (`--dir` to change it): `.env`, `backups/`, `deploys.log`, and the compose file, `VERSION` and these scripts copied from the bundle.

## Before the event: set the clocks

Offline, the laptops have no NTP source, so set every clock (admin laptop, Proxmox hosts, Kali laptops) correctly before the event. Caddy's certificates are only valid from the moment they were issued, and the Proxmox API rejects tickets and tokens when clocks disagree.

The web app needs no internet at runtime. Its fonts are bundled from `@fontsource`, with no CDN.

## Build the bundle at home

On a machine on the home network with Docker and a checkout of the repo, pick a commit of `main` that GitLab CI built and deployed. CI tags images with the 7-character commit, so take it from `git log` or the LAN server's `deploys.log`:

```bash
docker login registry.local.infernokun.com     # once
ops/event/make-bundle.sh 1a2b3c4 --out /media/$USER/USBSTICK
```

It pulls `registry.local.infernokun.com/infernokun/project-amaterasu/amaterasu-rest` and `amaterasu-web` at that tag, plus the pinned third-party images (postgres, redis, caddy, dnsmasq). It `docker save`s them with the compose file, `.env.example`, `ops/` and a `VERSION` file naming the images, and writes three files:

```
amaterasu-1a2b3c4.tar.gz  amaterasu-1a2b3c4.tar.gz.sha256  amaterasu.sh
```

`--dry-run` lists what would go in. `--lab-server` adds what Docker lab servers need: the Docker packages for each `--host-os` (default `ubuntu-26.04`), the agent image and the lab images (see [Docker lab servers](../docker-host/README.md)). If the registry is out of reach, check out the commit and use `--build`, which builds rest and web from the checkout, the way CI does. The bundle holds every image of every profile except the Proxmox mock, so `tls` and `dns` can be turned on later at the event.

## Install

Copy the three files from the stick to the laptop, check them, and install:

```bash
sha256sum -c amaterasu-1a2b3c4.tar.gz.sha256
bash amaterasu.sh install amaterasu-1a2b3c4.tar.gz --address 192.168.20.10 --admin-address 192.168.10.10 \
  --hostname ctf.internal --admin-hostname admin.ctf.internal --tls --dns
```

`install` takes these steps:
- Checks the archive against its `.sha256`, if one is next to it.
- Loads the images with `docker load` and checks that every image the chosen profiles need is now present. A missing one stops it, with the image name.
- Creates `.env` from `.env.example` with a generated `POSTGRES_PASSWORD`, `REDIS_PASSWORD` and `ENCRYPTION_KEY` (mode 600, never printed). `REGISTRY`, `NAMESPACE` and `TAG` come from the bundle's `VERSION`.
- Starts everything with `docker compose up -d --pull never` and waits until the API and web are healthy.

An existing `.env` is kept as it is. The address, hostname, `--tls` and `--dns` options only fill in a new `.env`. To change them later, edit `.env` and run `docker compose up -d --pull never` in `~/amaterasu`.

**Admin password.** Sign in as `amaterasu_admin`. `ADMIN_PASSWORD` is left blank, so the API generates a password on the first start and logs it once:

```bash
docker compose --project-directory ~/amaterasu logs amaterasu-rest | grep "generated password"
```

That log line is gone once the container is recreated, for example by `upgrade`. To get back in, set a new password:

```bash
~/amaterasu/ops/event/amaterasu.sh reset-admin-password
```

It generates a password with `openssl rand`, writes it to `.env` as `ADMIN_PASSWORD` (mode 600 is kept), recreates only the API container, waits until it is healthy and has applied the password, and prints the password once. This is the one command that prints a secret from `.env`. The API signs out the admin's existing sessions when the password changes.

When `ADMIN_PASSWORD` is set, the API applies it to `amaterasu_admin` on every start, so `.env` wins: a password changed in the UI for that account is overwritten at the next start (or `upgrade`) while `ADMIN_PASSWORD` is set. To keep a password changed in the UI instead, blank `ADMIN_PASSWORD` in `.env`. Setting `ADMIN_PASSWORD` by hand and running `docker compose --project-directory ~/amaterasu up -d --pull never amaterasu-rest` works too.

**Classification banner.** Every page shows a marking above and below it, `UNCLASSIFIED` unless `.env` sets `AMATERASU_CLASSIFICATION` (`NONE` hides it; also `CUI`, `CONFIDENTIAL`, `SECRET`, `TOP_SECRET`, `TOP_SECRET_SCI`). Change it with `docker compose --project-directory ~/amaterasu up -d --pull never amaterasu-rest`.

## Upgrade

Build a bundle of the new commit at home, carry it in the same way, check it, then:

```bash
~/amaterasu/ops/event/amaterasu.sh upgrade amaterasu-5d6e7f8.tar.gz
```

It takes the same care as the LAN deploy (`ci/deploy.sh`):

1. Verifies the checksum, loads the images and checks they are all present.
2. Waits while a lab is starting (an open lab action, or a VM whose guest agent has not answered), up to `LAB_WAIT_SECONDS` (900). `SKIP_LAB_CHECK=true` skips the wait.
3. Dumps the database to `backups/amaterasu-before-<sha>.dump` and checks the dump with `pg_restore -l`. No dump, no upgrade.
4. Copies in the bundle's compose file and scripts, and sets `REGISTRY`/`NAMESPACE`/`TAG` from its `VERSION`.
5. Runs `docker compose up -d --pull never`, appends to `deploys.log` and waits for every service to be healthy.

The previous images stay loaded. To roll back, set `TAG` back in `.env`, run `docker compose up -d --pull never`, and restore the dump if the API changed the schema. `amaterasu.sh status` shows the tag, containers, newest dumps and last upgrades. `amaterasu.sh backup-now` takes a `pg_dump` on demand into `backups/`.

## HTTPS: the `tls` profile

The web container serves plain HTTP. Over plain HTTP the app works, but the browser blocks the clipboard copy buttons and the refresh cookie is not marked Secure, so use HTTPS at an event.

`--tls` (or `tls` in `COMPOSE_PROFILES`) runs Caddy on ports 443 and 80 of every interface. It serves certificates from its own CA for each address and name in `TLS_SITES` (`install` fills this in from the addresses and hostnames), and redirects HTTP to HTTPS. Caddy uses the host network, so a browser that connects by IP gets the certificate for the address it used. It proxies to the web container on `127.0.0.1:WEB_PORT`; that is 8764, because it can't be 80 with `tls`. It also sends `X-Forwarded-Proto: https`, which nginx passes on, so the API marks the refresh cookie Secure.

Players will see a certificate warning unless their browser trusts Caddy's root certificate. Copy it out with:

```bash
~/amaterasu/ops/event/amaterasu.sh tls-root    # writes ~/amaterasu/amaterasu-root.crt and prints its fingerprint
```

The root lives in the `amaterasu-tls` volume at `/data/caddy/pki/authorities/local/root.crt`. It is valid for 10 years and survives restarts and upgrades, but not `docker compose down -v`. So install it on the event's Kali laptops once:

```bash
sudo cp amaterasu-root.crt /usr/local/share/ca-certificates/ && sudo update-ca-certificates
```

Firefox keeps its own list. Either import the file under Settings, Privacy & Security, Certificates, View Certificates, Authorities, or list it in `/etc/firefox/policies/policies.json` as `{"policies": {"Certificates": {"Install": ["/usr/local/share/ca-certificates/amaterasu-root.crt"]}}}`.

## Event DNS: the `dns` profile

`--dns` (or `dns` in `COMPOSE_PROFILES`) runs dnsmasq so people can type a name instead of an address. It only knows the event's names:

| Variable | Example | |
| -------- | ------- | - |
| `EVENT_HOSTNAME` / `EVENT_ADDRESS` | `ctf.internal` / `192.168.20.10` | The players' name and address |
| `ADMIN_HOSTNAME` / `ADMIN_ADDRESS` | `admin.ctf.internal` / `192.168.10.10` | Optional management name; without an address it also answers the player address |
| `DNS_BIND` | `192.168.20.10` | The only address port 53 is published on |
| `DNS_UPSTREAM` | blank | Where other names go. Blank answers them NXDOMAIN, since there is no internet |

It also answers NXDOMAIN for `use-application-dns.net`, which tells Firefox not to switch on DNS over HTTPS by itself. Port 53 is published on `DNS_BIND` only, so it doesn't clash with systemd-resolved on `127.0.0.53`; never set `DNS_BIND` to `0.0.0.0`. Clients only use it if the Wi-Fi router's DHCP hands out `192.168.20.10` as the DNS server.

## More sites and names

Services run next to Amaterasu on the same laptop can use its HTTPS and DNS without changing this repo:

| Setting | Default | What |
| ------- | ------- | ---- |
| `TLS_EXTRA_SITES` | `./ops/event/sites` | A folder of `*.caddy` files; the `tls` profile's Caddy imports them, so their sites get certificates from the event CA too |
| `DNS_EXTRA_DIR` | `./ops/event/dns.d` | A folder of `*.conf` files in dnsmasq syntax (`address=/files.ctf.internal/192.168.20.10`); the `dns` profile answers those names too |

Restart `amaterasu-tls` or `amaterasu-dns` after changing the files.

## Directory sync (optional)

The API can keep an [lldap](https://github.com/lldap/lldap) directory in step with Amaterasu's accounts, so other services that sign in against LDAP accept the same username and password. Amaterasu stays the source of truth: it writes each account, its password and its groups whenever it knows the password (sign-in, an admin creating the account or resetting its password, a password change), removes disabled and deleted accounts, and checks the whole directory every 5 minutes. Groups: `players` (everyone), `event-staff` (admins and staff) and `team-<name>`.

| Setting | Default | What |
| ------- | ------- | ---- |
| `HUB_LDAP_SYNC` | `false` | Turns it on |
| `HUB_LDAP_BASE_DN` | `dc=event,dc=internal` | The directory's base DN |
| `HUB_LDAP_ADMIN_PASSWORD` | blank | lldap's `admin` password |
| `HUB_DOMAIN` | `EVENT_HOSTNAME` | Accounts' email addresses are `<username>@HUB_DOMAIN` |
| `HUB_LDAP_HTTP_URL`, `HUB_LDAP_URL` | `http://hub-ldap:17170`, `ldap://hub-ldap:3890` | Where lldap is; the defaults reach a container named `hub-ldap` on Amaterasu's network |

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

Caddy runs on the host network, so these rules apply to it. Ports Docker publishes (the web container's `WEB_PORT`, DNS) skip ufw, because Docker adds its own rules ahead of it. To stop players reaching the web container's plain HTTP port directly when `tls` is on, drop it in Docker's own chain, e.g. `sudo iptables -I DOCKER-USER -i wlan0 -p tcp -m conntrack --ctorigdstport 8764 -j DROP`, where `wlan0` is the player interface. The API itself is published on loopback only.
