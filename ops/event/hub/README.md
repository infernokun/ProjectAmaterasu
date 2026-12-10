# Player services (the `hub` profile)

Services the players use next to Amaterasu, all on the admin laptop, each with its own name under the event domain and served over HTTPS by the `tls` profile's Caddy. The event DNS (`dns` profile) already answers every name under `EVENT_HOSTNAME`, so nothing else needs DNS entries.

| Name | Service | Sign-in |
| ---- | ------- | ------- |
| `home.` | The players' start page (`home/index.html`): links and lab basics | none |
| `wiki.` | BookStack: the official cheat sheets (read-only) and players' own books | guests read, event accounts write their own books, `event-staff` administers |
| `files.` | Nextcloud | event account |
| `chat.` | Rocket.Chat (8.9 LTS: 9.0 puts LDAP behind a paid plan) | event account |
| `pad.` | HedgeDoc | event account to create notes; shared notes editable by link |
| `cyberchef.` `tools.` `devdocs.` `gtfobins.` `lolbas.` `draw.` `paste.` | CyberChef, IT-Tools, DevDocs, GTFOBins, LOLBAS, draw.io, PrivateBin | none |
| `status.` | Uptime Kuma | organizers only |

The names are under `HUB_DOMAIN`, which defaults to `EVENT_HOSTNAME` (so `home.ctf.internal` for `ctf.internal`). Set `HUB_DOMAIN` in `.env` to put them elsewhere, for example `HUB_DOMAIN=event.internal` for `home.event.internal` while Amaterasu stays at `ctf.event.internal`; the event DNS answers each service name, the home page and the Kali bookmarks still point at `EVENT_HOSTNAME` for Amaterasu, and `hub-configure` updates the apps that store their own address (Nextcloud's trusted domain; Rocket.Chat follows its environment). Run `kali` again afterwards for new bookmarks. Every service publishes on `127.0.0.1` only (ports 8770-8783); Caddy is the only way in.

## Accounts: one password everywhere

`hub-ldap` is an [lldap](https://github.com/lldap/lldap) directory. Amaterasu is the source of truth: with `HUB_LDAP_SYNC=true` the API writes each account, its password and its groups into the directory whenever it knows the password (sign-in, account created by an admin, password change or reset). Existing players appear in the directory at their next Amaterasu sign-in. Players change their password in Amaterasu only; the services have password changes and registration turned off.

Groups the API keeps: `players` (everyone), `event-staff` (Amaterasu admins and staff), `team-<name>` per team. BookStack maps `event-staff` to its Admin role; Nextcloud sees all of them as groups for sharing.

The apps read the directory as `hub-bind`, a read-only account. Nextcloud has a local `hub-admin` account for when the directory is down, and Uptime Kuma has only that one (`HUB_*_ADMIN_PASSWORD` in `.env`). Rocket.Chat's `hub-admin` signs in over its API only: LDAP fallback is off, because it would keep accepting old passwords and disabled players. BookStack and HedgeDoc only use the directory.

Disabling or deleting a player in Amaterasu removes them from the directory, so no new sign-in works anywhere. `hub-guard` ends what they already had open: every 20 seconds (`HUB_GUARD_INTERVAL`) it compares the apps with the directory and, for anyone no longer in it,

- deletes their BookStack sessions (BookStack keeps sessions in its database for this) and remember-me token;
- deletes their HedgeDoc sessions;
- deletes their Nextcloud sessions and app passwords (desktop and phone clients sign in again);
- deactivates their Rocket.Chat account, which logs it out everywhere.

When the player is enabled again and signs in to Amaterasu, the guard reactivates their Rocket.Chat account; the other apps just take the next sign-in. The guard also gives `event-staff` members Rocket.Chat's admin role once they have signed in to chat, and takes it from directory users who leave the group (Rocket.Chat's own LDAP role sync is an Enterprise feature). Local accounts (`hub-admin`, bots) are never touched, and if the directory can't be read the guard changes nothing. `docker compose logs hub-guard` shows what it did.

## Set up

On an installed admin laptop (`ops/event/README.md`), with `EVENT_HOSTNAME` set in `.env`:

```bash
~/amaterasu/ops/event/amaterasu.sh hub-setup
```

It generates the `HUB_*` secrets in `.env` (hex, mode 600, never printed), adds `tls` and `hub` to `COMPOSE_PROFILES`, sets `HUB_PROXY=on` and `HUB_LDAP_SYNC=true`, moves the web container off port 80 for Caddy, adds the event hostnames to `TLS_SITES`, and starts everything. Then it configures the apps (`hub-configure` repeats only this part; it is safe to run again):

- directory: the `hub-bind` account and the `players` and `event-staff` groups;
- BookStack: public viewing, new accounts get the Editor role, `event-staff` is Admin, and the cheat sheets (below);
- Nextcloud: the LDAP connection, no app store, no sample files;
- Rocket.Chat: `#help` and a read-only `#announcements`, joined by default;
- Uptime Kuma: the `hub-admin` account, a monitor per service and the public page players see at `https://status.<domain>`.

## Cheat sheets

The official sheets are Markdown in `wiki/`, one folder per book: `NN-book/_book.md` (line 1 `# Book name`, line 3 a one-sentence description) and `NN-page.md` (line 1 `# Page name`, then the page). The numbers set the order. They are generic technique (Linux, logs, packets, Security Onion, Windows, SQL, Python, web, encodings), written to help with the labs without answering any of them.

```bash
~/amaterasu/ops/event/amaterasu.sh hub-wiki    # load them again after changing wiki/
```

`hub-setup` and `hub-configure` load them too. They land on a **Cheat Sheets** shelf through BookStack's API (a `hub-sheets` token for the built-in admin, kept in `.env` as `HUB_WIKI_API_ID`/`HUB_WIKI_API_SECRET`). Each official book and page is tagged `hub-sheet`, so loading again updates them in place, puts back anything edited in the wiki, and removes books and pages no longer in `wiki/`. Everyone can read the official books; only BookStack's Admin role (`event-staff`) can change them. Players with an account write their own books next to them, and those are never touched.

## Kali laptops

```bash
~/amaterasu/ops/event/amaterasu.sh kali    # writes ~/amaterasu/kali/
```

Copy `kali/` to each Kali laptop and run `sudo sh install.sh`. It trusts the event CA (system-wide, in Firefox, and in Chromium for every user when `certutil` from libnss3-tools is there) and installs browser policies for Firefox (`policies.json`) and Chromium (`chromium.json`): the event home page as start and home page, a bookmarks folder on the toolbar (named by `HUB_BOOKMARKS_FOLDER` in `.env`, default `Event`), DNS over HTTPS off.

## Resources

About 3 GB of RAM in use with everything idle; `mem_limit` caps each service (Rocket.Chat 1.5 GB, Nextcloud 1 GB, Mongo 768 MB). GTFOBins and LOLBAS are built once from pinned commits (`static-site/Dockerfile`), and `hub-guard` from `guard/`; `make-bundle.sh` builds them when they are missing, so the bundle carries every image and nothing is downloaded at the event.

## The directory admin UI

lldap's web UI is on `127.0.0.1:8783` of the admin laptop. From an organizer machine: `ssh -L 8783:127.0.0.1:8783 <admin laptop>` and open `http://localhost:8783` as `admin` with `HUB_LDAP_ADMIN_PASSWORD` from `.env`. Don't change players' passwords there: the next Amaterasu sign-in or reset overwrites them.
