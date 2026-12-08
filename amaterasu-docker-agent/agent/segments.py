"""Shared segments: a copy's network stretched to another host (a Proxmox SDN VXLAN vnet) over VXLAN.

The agent adds one VXLAN port per segment to the network's bridge, with head-end replication to each
peer (one all-zero FDB entry per peer), the way Proxmox SDN builds a VXLAN zone. See API.md, Segments.
"""

import asyncio
import hashlib
import ipaddress
import json
import logging

from .errors import BadRequest, Conflict

LOGGER = logging.getLogger(__name__)
DEVICE_PREFIX = "amvx"
MTU = 1450
MAX_VNI = 16777215


def device_name(project, network):
    return DEVICE_PREFIX + hashlib.sha256(f"{project}/{network}".encode()).hexdigest()[:10]


async def _run(*args, timeout=15):
    try:
        process = await asyncio.create_subprocess_exec(
            *args, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE)
    except OSError as e:
        return 127, "", f"{args[0]} could not be started: {e.strerror or e}"
    try:
        out, err = await asyncio.wait_for(process.communicate(), timeout)
    except asyncio.TimeoutError:
        process.kill()
        await process.wait()
        return 124, "", f"{args[0]} timed out"
    return process.returncode, out.decode(errors="replace"), err.decode(errors="replace").strip()


def validate(segments, networks, config):
    """PUT's segments checked against the copy's networks and the host's settings; returns them normalized."""
    if segments is None:
        return []
    if not isinstance(segments, list):
        raise BadRequest("segments must be a list")
    if segments and not config.vxlan_peers:
        raise BadRequest("This host has no AGENT_VXLAN_PEERS; it cannot join shared segments")
    if segments and not config.vxlan_local:
        raise BadRequest("Set AGENT_VXLAN_LOCAL (or AGENT_LISTEN) to this host's management address")
    allowed = {str(ipaddress.ip_address(p)) for p in config.vxlan_peers}
    result, seen_networks, seen_vnis = [], set(), set()
    for item in segments:
        if not isinstance(item, dict):
            raise BadRequest("Each segment needs network, vni and peers")
        network, vni, peers = item.get("network"), item.get("vni"), item.get("peers")
        if not isinstance(network, str) or network not in networks:
            raise BadRequest(f"Segment network {network!r} is not a network of the compose file")
        if not isinstance(vni, int) or isinstance(vni, bool) or not 1 <= vni <= MAX_VNI:
            raise BadRequest(f"Segment {network}: vni must be 1-{MAX_VNI}")
        if network in seen_networks or vni in seen_vnis:
            raise BadRequest(f"Segment {network}: each network and vni may appear once")
        if not isinstance(peers, list) or not peers:
            raise BadRequest(f"Segment {network}: peers must list at least one address")
        clean = []
        for peer in peers:
            try:
                address = str(ipaddress.ip_address(str(peer)))
            except ValueError:
                raise BadRequest(f"Segment {network}: {peer!r} is not an IP address")
            if address not in allowed:
                raise BadRequest(f"Segment {network}: {address} is not in AGENT_VXLAN_PEERS")
            if address not in clean:
                clean.append(address)
        definition = networks[network] or {}
        if not (definition.get("ipam") or {}).get("config"):
            raise BadRequest(f"Segment {network}: the network needs a fixed ipam subnet, the one the VMs use")
        seen_networks.add(network)
        seen_vnis.add(vni)
        result.append({"network": network, "vni": vni, "peers": clean})
    return result


def check_vnis(project, segments, other_metas):
    """A VNI is one segment per host: two copies on one VNI would share a network."""
    mine = {s["vni"] for s in segments}
    for other, meta in other_metas:
        if other == project or not meta:
            continue
        taken = mine & {s["vni"] for s in meta.get("segments") or []}
        if taken:
            raise Conflict(f"VNI {', '.join(map(str, sorted(taken)))} is already used by copy {other}")


class Segments:
    def __init__(self, config, run=_run):
        self.config = config
        self.run = run

    async def _link(self, name):
        code, out, _ = await self.run("ip", "-j", "-d", "link", "show", "dev", name)
        if code != 0:
            return None
        try:
            return (json.loads(out) or [None])[0]
        except ValueError:
            return None

    async def _check(self, *args):
        code, _, err = await self.run(*args)
        if code != 0:
            raise RuntimeError(f"{' '.join(args)}: {err or 'failed'}")

    async def ensure(self, project, segment, bridge):
        """Creates or repairs the segment's VXLAN port on bridge; returns the device name."""
        name = device_name(project, segment["network"])
        if await self._link(bridge) is None:
            raise RuntimeError(f"bridge {bridge} does not exist; is the copy running?")
        link = await self._link(name)
        info = ((link or {}).get("linkinfo") or {}).get("info_data") or {}
        if link and (info.get("id") != segment["vni"] or link.get("master") != bridge
                     or "UP" not in (link.get("flags") or [])):
            await self.run("ip", "link", "del", name)
            link = None
        if link is None:
            await self._check("ip", "link", "add", name, "type", "vxlan", "id", str(segment["vni"]),
                              "local", self.config.vxlan_local, "dstport", str(self.config.vxlan_port), "nolearning")
            for peer in segment["peers"]:
                await self._check("bridge", "fdb", "append", "00:00:00:00:00:00", "dev", name, "dst", peer)
            await self._check("ip", "link", "set", name, "mtu", str(MTU), "master", bridge, "up")
            LOGGER.info("Segment %s of %s: vni %s to %s on %s", segment["network"], project, segment["vni"],
                        ",".join(segment["peers"]), bridge)
        return name

    async def remove(self, project, segments):
        for segment in segments:
            name = device_name(project, segment["network"])
            if await self._link(name) is not None:
                await self.run("ip", "link", "del", name)

    async def state(self, project, segment, bridge):
        name = device_name(project, segment["network"])
        link = await self._link(name)
        return {**segment, "device": name, "bridge": bridge,
                "up": bool(link and link.get("master") == bridge and "UP" in (link.get("flags") or []))}
