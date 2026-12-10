# Player services (the `hub` profile)

Services the players use next to Amaterasu, all on the admin laptop, each with its own name under the event domain and served over HTTPS by the `tls` profile's Caddy. The event DNS (`dns` profile) already answers every name under `EVENT_HOSTNAME`, so nothing else needs DNS entries.

| Name | Service | Sign-in |
| ---- | ------- | ------- |
| `home.` | The players' start page (`home/index.html`): links and lab basics | none |
| `wiki.` | BookStack: cheat sheets | guests read, event accounts edit, `event-staff` administers |
| `files.` | Nextcloud | event account |
| `chat.` | Rocket.Chat (8.9 LTS: 9.0 puts LDAP behind a paid plan) | event account |
| `pad.` | HedgeDoc | event account to create notes; shared notes editable by link |
| `cyberchef.` `tools.` `devdocs.` `gtfobins.` `lolbas.` `draw.` `paste.` | CyberChef, IT-Tools, DevDocs, GTFOBins, LOLBAS, draw.io, PrivateBin | none |
| `status.` | Uptime Kuma | organizers only |

The names are under `HUB_DOMAIN`, which defaults to `EVENT_HOSTNAME` (so `home.ctf.internal` for `ctf.internal`). Every service publishes on `127.0.0.1` only (ports 8770-8783); Caddy is the only way in.

## Accounts: one password everywhere

`hub-ldap` is an [lldap](https://github.com/lldap/lldap) directory. Amaterasu is the source of truth: with `HUB_LDAP_SYNC=true` the API writes each account, its password and its groups into the directory whenever it knows the password (sign-in, account created by an admin, password change or reset). Existing players appear in the directory at their next Amaterasu sign-in. Players change their password in Amaterasu only; the services have password changes and registration turned off.

Groups the API keeps: `players` (everyone), `event-staff` (Amaterasu admins and staff), `team-<name>` per team. BookStack maps `event-staff` to its Admin role; Nextcloud sees all of them as groups for sharing.

The apps read the directory as `hub-bind`, a read-only account. Nextcloud has a local `hub-admin` account for when the directory is down, and Uptime Kuma has only that one (`HUB_*_ADMIN_PASSWORD` in `.env`). Rocket.Chat's `hub-admin` signs in over its API only: LDAP fallback is off, because it would keep accepting old passwords and disabled players. BookStack and HedgeDoc only use the directory.

Disabling a player in Amaterasu removes them from the directory, so no new sign-in works anywhere. Sessions they already have in a service last until that service expires them.

## Set up

On an installed admin laptop (`ops/event/README.md`), with `EVENT_HOSTNAME` set in `.env`:

```bash
~/amaterasu/ops/event/amaterasu.sh hub-setup
```

It generates the `HUB_*` secrets in `.env` (hex, mode 600, never printed), adds `tls` and `hub` to `COMPOSE_PROFILES`, sets `HUB_PROXY=on` and `HUB_LDAP_SYNC=true`, moves the web container off port 80 for Caddy, adds the event hostnames to `TLS_SITES`, and starts everything. Then it configures the apps (`hub-configure` repeats only this part; it is safe to run again):

- directory: the `hub-bind` account and the `players` and `event-staff` groups;
- BookStack: public viewing, new accounts get the Editor role, `event-staff` is Admin;
- Nextcloud: the LDAP connection, no app store, no sample files;
- Rocket.Chat: `#help` and a read-only `#announcements`, joined by default;
- Uptime Kuma: the `hub-admin` account, a monitor per service and the public page players see at `https://status.<domain>`.

## Kali laptops

```bash
~/amaterasu/ops/event/amaterasu.sh kali    # writes ~/amaterasu/kali/
```

Copy `kali/` to each Kali laptop and run `sudo sh install.sh`. It trusts the event CA system-wide and in Firefox and installs a `policies.json`: the home page, an Event bookmarks folder on the toolbar, DNS over HTTPS off.

## Resources

About 3 GB of RAM in use with everything idle; `mem_limit` caps each service (Rocket.Chat 1.5 GB, Nextcloud 1 GB, Mongo 768 MB). GTFOBins and LOLBAS are built once from pinned commits (`static-site/Dockerfile`); `make-bundle.sh` builds them when they are missing, so the bundle carries every image and nothing is downloaded at the event.

## The directory admin UI

lldap's web UI is on `127.0.0.1:8783` of the admin laptop. From an organizer machine: `ssh -L 8783:127.0.0.1:8783 <admin laptop>` and open `http://localhost:8783` as `admin` with `HUB_LDAP_ADMIN_PASSWORD` from `.env`. Don't change players' passwords there: the next Amaterasu sign-in or reset overwrites them.
