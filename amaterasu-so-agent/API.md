# Amaterasu Security Onion agent: API v1

The agent runs on the Security Onion node and is the only thing the Amaterasu API talks to on it. It keeps
lab datasets and loads them into Security Onion, or removes them, on request.

- Base URL: `https://<management address>:9443` (`AGENT_LISTEN`, `AGENT_PORT`).
- TLS with a self-signed certificate made on first start, or one you provide (`AGENT_TLS_CERT`,
  `AGENT_TLS_KEY`). Its SHA-256 fingerprint is logged at start and returned by `/v1/health`.
- Every `/v1` call needs `Authorization: Bearer <token>`. A missing or wrong token gets `401`.
- Bodies are JSON except a dataset upload (a tar). Field names are camelCase, as the Docker agent's.

## Errors

The same body as the Docker agent's:

```json
{"error": {"code": "conflict", "message": "dead-air is loaded; unload it before replacing it", "details": []}}
```

| HTTP | `code` | When |
| ---- | ------ | ---- |
| 400 | `bad_request` | Malformed JSON, a bad dataset name, an upload with no `Content-Length` |
| 401 | `unauthorized` | No or wrong bearer token |
| 404 | `not_found` | Unknown dataset or route; loading a dataset that is not staged |
| 409 | `conflict` | Replacing or removing a loaded dataset, or one being loaded or unloaded |
| 413 | `too_large` | An upload over `AGENT_MAX_UPLOAD_MB` (default 4096) |
| 422 | `invalid_dataset` | Not a tar, empty, holding anything but `pcap/*.pcap`, `evtx/*.evtx`, `ndjson/*.ndjson`, `kibana/*.ndjson`, or with ndjson records for anything but a `logs-*` data stream (or with their own `pipeline`) |
| 502 | `helper_error` | The helper failed; `details` has the last lines of its output |
| 504 | `timeout` | The helper ran past `AGENT_CMD_TIMEOUT` (reads) or `AGENT_JOB_TIMEOUT` (loads) |

A dataset name is 2-63 lowercase letters, digits and dashes, starting with a letter or digit.

## Health

### `GET /healthz`

No auth. `200 {"status": "ok"}`.

### `GET /v1/health`

```json
{
  "status": "ok",
  "agent": {"version": "0.3.0", "revision": "abc1234", "features": ["kibana"]},
  "securityOnion": {"version": "3.4.0", "hostname": "securityonion-main"},
  "elasticsearch": {"ok": true, "status": "green"},
  "tls": {"fingerprintSha256": "AB:CD:..."},
  "problems": []
}
```

`status` is `degraded`, with `problems`, when the helper cannot run or Elasticsearch is red or not
answering. Yellow is normal on a single node. `agent.features` lists what this agent can do beyond loading
records (`kibana`: datasets may carry Kibana objects), so a tool can leave out what an older agent would refuse.

### `GET /v1/stats`

The node's CPU, memory and disk (`/nsm`) in the Docker agent's fields: sizes in GiB, `cpuUsagePercent` over
one second, `uptime` in seconds, and `bytes` with the exact sizes.

```json
{"hostname": "securityonion-main", "osName": "Oracle Linux Server", "osVersion": "9.6", "cpu": 8,
 "cpuUsagePercent": 21.4, "totalRam": 30.9, "availableRam": 6.2, "usedRam": 24.7, "totalDiskSpace": 410.2,
 "availableDiskSpace": 352.0, "usedDiskSpace": 58.2, "uptime": 86400, "bytes": {"totalRam": 33180000000, "…": 0}}
```

## Datasets

A dataset as every call returns it:

```json
{
  "name": "netwatch-dead-air",
  "state": "loaded",
  "staged": {"sha256": "…", "size": 21708800, "stagedAt": 1797300000.1,
             "files": {"pcap": 4, "evtx": 0, "ndjson": 0, "kibana": 0}},
  "loaded": true,
  "loadedAt": 1797300066.4,
  "records": 16503,
  "expectedRecords": 16503,
  "shortOf": null,
  "kibana": null,
  "job": {"action": "load", "state": "succeeded", "message": "16503 records in 66s", "requestedAt": 1797300000.2,
          "startedAt": 1797300000.3, "finishedAt": 1797300066.4}
}
```

`kibana` is `null` unless the loaded dataset carries Kibana objects (below); then it is
`{"space": "<name>", "objects": 31}`, or `{"space": "<name>", "error": "…"}` when the import failed.

| `state` | Meaning |
| ------- | ------- |
| `missing` | Not staged (a load was asked for one that was then removed) |
| `not_loaded` | Staged, nothing in Security Onion |
| `loading`, `unloading` | A job is queued or running |
| `loaded` | The load finished; see `shortOf` |
| `failed` | The last load or unload (`job.action`) failed; `job.message` says why. A failed load was cleaned up, and its records are cleared again by the next load or unload, which catches records that arrive late. A failed unload may have left records: unload again |
| `partial` | A load or unload died before finishing (the node or the agent went down). Unload, or load again, cleans it up |

`records` is only in `GET /v1/datasets/{name}`, counted from Elasticsearch now; `expectedRecords` is the
count the load ended with. Zeek and Suricata records reach Elasticsearch a minute or more after
`so-import-pcap` returns, so a load waits for the count the last full load of the dataset reached (the
first time, until the count holds still for a minute) before it says `loaded`, and an unload keeps deleting
until a minute passes with nothing more. A load whose count is still below the last full load's after 15
minutes is `loaded` with `shortOf` set to that count (`null` otherwise), and the next load waits for the
lower count; a load that sees no records at all in 15 minutes fails. Times are Unix seconds.

Since 0.3.0: Elasticsearch errors fail a load or unload (0.2.0 could take one for an empty answer), a
failed unload is `failed` (0.2.0 showed `loaded`), and `shortOf` is new.

### Kibana objects

A dataset may also carry `kibana/*.ndjson`: Kibana saved objects (data views, dashboards, Lens
visualizations, saved searches, a space's advanced settings) in Kibana's export format. A load, once the
records are in:

- creates the Kibana space whose id is the dataset's name, named after it (`dead-air` becomes *Dead Air*),
  unless it exists;
- imports each file into that space, replacing objects with the same ids (`overwrite=true`). Ids that
  exist in another space get new ones in this space, with references between the objects kept.

An unload deletes that space with everything in it. The agent owns the space named after a dataset with
Kibana objects: don't keep anything else in it. Grant players access to it with a Kibana role whose
privileges name `space:<dataset>`.

Kibana is an extra: when the import fails, the records still load, `kibana.error` and the job's message say
why, and the next load (after an unload) tries again. Kibana is reached as Security Onion's own scripts
reach it (`AMATERASU_SO_KIBANA`, default `http://localhost:5601`, with the credentials in
`AMATERASU_SO_CURL_CONFIG`, default `/opt/so/conf/elasticsearch/curl.config`).

### `GET /v1/datasets`

`{"datasets": [ … ]}`, every staged or loaded dataset.

### `GET /v1/datasets/{name}`

One dataset with `records`. `404` when the node knows nothing of it.

### `PUT /v1/datasets/{name}`

Body: the dataset tar, with `Content-Length`. Validated, then kept on the node; `200` with the dataset.
Replaces a dataset that is not loaded; `409` for one that is.

### `DELETE /v1/datasets/{name}`

Removes a staged dataset that is not loaded: `{"name": "…", "removed": true}`, or `false` when there was
none. `409` while it is loaded.

### `POST /v1/datasets/{name}/load` and `POST /v1/datasets/{name}/unload`

`202` with the dataset; the work runs in the background, one job at a time on the node. Poll
`GET /v1/datasets/{name}` until `state` is `loaded` or `not_loaded` (or `failed`). Both are safe to
repeat: loading a loaded dataset or unloading one that is not loaded succeeds and changes nothing. Asking
for the other action while a job waits changes what that job will do; while one runs, the other is queued
after it. Load needs the dataset staged (`404` otherwise); unload works from the state file even when the
dataset was removed.
