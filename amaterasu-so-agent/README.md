# amaterasu-so-agent

A small HTTPS service on the Security Onion node. The Amaterasu API drives it the way it drives the
[Docker agent](../amaterasu-docker-agent/README.md): when staff start a lab that has a Security Onion
dataset, the API asks the agent to load it; when they stop the lab, to unload it. A load imports the
dataset's packet captures and Windows event logs with Security Onion's own `so-import-pcap` and
`so-import-evtx`, replays recorded host data into Elasticsearch and imports the dataset's Kibana objects
(dashboards, saved searches) into a Kibana space of its own. An unload deletes every record, stored packet
and carved file that load made, and that space, so a lab can start, stop and start again on the same node
and look the same each time. The API is in [API.md](API.md).

It uses only the Python that Security Onion ships (3.9 on 3.x) and its standard library: nothing to
install on an air-gapped node.

## How it runs

| Piece | Where | Runs as |
| ----- | ----- | ------- |
| The agent (`main.py`, `soagent/`) | `/opt/amaterasu-so-agent`, systemd unit `amaterasu-so-agent` | `amaterasu-so`, unprivileged |
| The helper (`helper/amaterasu-so-helper`) | `/usr/local/sbin/amaterasu-so-helper` | root, through one sudoers rule |
| Token, certificate, settings | `/etc/amaterasu-so-agent` (`token`, `tls.crt`, `tls.key`, `agent.env`) | mode 600, `amaterasu-so` |
| Datasets and what is loaded | `/opt/amaterasu-so/datasets`, `/opt/amaterasu-so/state` | root |

The agent parses HTTP and holds the token; the helper does the work that needs root, and accepts only its
commands and a dataset name. Loads and unloads run one at a time in the background; the API answers at
once and `GET /v1/datasets/{name}` shows progress.

## Install or upgrade

Build the package on a machine with the repo, copy it over and run the installer as root:

```bash
npm run package                      # dist/amaterasu-so-agent-<version>.tar.gz
scp dist/amaterasu-so-agent-*.tar.gz analyst@so-node:
ssh analyst@so-node
tar -xzf amaterasu-so-agent-*.tar.gz && cd amaterasu-so-agent-*/
sudo sh install.sh --listen 192.168.10.15 --allow 192.168.10.10
```

- `--listen` is the node's management address; `--port` changes 9443 (Security Onion itself uses 8443).
- `--allow` is the Amaterasu server. The installer opens the port to it in Security Onion's firewall
  through Security Onion's own config, so the next highstate keeps it. The agent owns `customhostgroup0`
  and `customportgroup0` in `/opt/so/saltstack/local/pillar/firewall/soc_firewall.sls` and sets them to
  exactly that address and port. Use
  `--role` on a node that is not a standalone.
- Upgrades keep the token, the certificate and the datasets.

Then in Amaterasu, Admin › Servers › Add server › Security Onion: the address, port 9443 and the token
from `sudo cat /etc/amaterasu-so-agent/token`. A lab uses a dataset when its environment names one
(*Security Onion dataset* in the lab builder, or `security_onion: {dataset: NAME}` in a lab's `lab.yaml`).

## Datasets

A dataset is a tar holding any of:

| Path | Loaded with | Records tagged |
| ---- | ----------- | -------------- |
| `pcap/*.pcap` | `so-import-pcap`: Zeek, Suricata, stored packets for PCAP pivots | `import.id` = the file's MD5 |
| `evtx/*.evtx` | `so-import-evtx` | `import.id` = the file's MD5 |
| `ndjson/*.ndjson` | Elasticsearch `_bulk` with `pipeline=_none`: `create` lines with their `logs-*` data stream (no other index, no `pipeline`), recorded from a real agent | `import.id` = `amaterasu-NAME` |
| `kibana/*.ndjson` | Kibana's saved-objects import, into a space named after the dataset (created if missing, deleted on unload) | (not records) |

Before replaying ndjson the helper maps `import.id` in each target data stream, since some (Elastic Defend's)
don't map fields they don't know and the tag would otherwise be unsearchable. Anything else in the tar is refused. Upload it with `PUT /v1/datasets/{name}` (the labs repo's
`lab push-dataset` does this). A dataset that is loaded cannot be replaced or removed until it is unloaded.

The same files always get the same import ids, so an unload finds every record even if the state file is
lost. A load marks itself partial before it starts, and an unload before it deletes; one that fails, or dies
with the node, stays partial and is cleaned up again before the next load and by an unload, so records that
arrive after a clean-up are never loaded twice. Every Elasticsearch answer is checked: an error fails the load
or unload instead of passing for an empty answer.

## Remove

```bash
sudo systemctl disable --now amaterasu-so-agent
sudo rm -rf /opt/amaterasu-so-agent /etc/amaterasu-so-agent /var/lib/amaterasu-so-agent \
  /etc/systemd/system/amaterasu-so-agent.service /etc/sudoers.d/zz-amaterasu-so-agent /usr/local/sbin/amaterasu-so-helper
```

Unload every dataset first (`/opt/amaterasu-so` keeps what is loaded), then remove it too.

## Development

```bash
npm test        # python3 -m unittest discover -s tests -t .
```

The tests run the real helper against fake `so-import-pcap`, `so-import-evtx` and
`so-elasticsearch-query` (`tests/fake_bin`), so they need no Security Onion. Run them on Python 3.9 as
well as CI's, since that is what Security Onion has. Run the agent locally:

```bash
AGENT_LISTEN=127.0.0.1 AGENT_CONFIG_DIR=/tmp/so-agent AGENT_DATA_DIR=/tmp/so-agent \
  AGENT_HELPER="python3 helper/amaterasu-so-helper" AMATERASU_SO_BASE=/tmp/so-agent/base \
  PATH=$PWD/tests/fake_bin:$PATH FAKE_SO_STORE=/tmp/so-agent/records.json \
  AMATERASU_SO_WORK=/tmp/so-agent/work AMATERASU_SO_IMPORTS=/tmp/so-agent/import python3 main.py
```
