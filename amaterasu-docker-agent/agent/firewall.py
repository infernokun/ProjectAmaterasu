"""Host rules that keep lab containers off the host itself (see API.md, Isolation).

Every lab network's bridge is named BRIDGE_PREFIX + a hash (compose.bridge_name), so two static rules cover
every copy, now and later: lab bridges cannot open connections to the host's own addresses (INPUT), nor out of
the lab bridges (DOCKER-USER). Replies to published connections are not NEW, so the bastion port still works.
"""

import asyncio
import logging

LOGGER = logging.getLogger(__name__)
BRIDGE_PREFIX = "amlab"
MATCH = BRIDGE_PREFIX + "+"
RULES = (
    ("INPUT", ["-i", MATCH, "-m", "conntrack", "--ctstate", "NEW", "-j", "DROP"]),
    ("DOCKER-USER", ["-i", MATCH, "!", "-o", MATCH, "-m", "conntrack", "--ctstate", "NEW", "-j", "DROP"]),
)


async def _iptables(*args, timeout=15):
    try:
        process = await asyncio.create_subprocess_exec(
            "iptables", "-w", "5", *args, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE)
    except OSError as e:
        return 127, f"iptables could not be started: {e.strerror or e}"
    try:
        _, err = await asyncio.wait_for(process.communicate(), timeout)
    except asyncio.TimeoutError:
        process.kill()
        await process.wait()
        return 124, "iptables timed out"
    return process.returncode, err.decode(errors="replace").strip()


class HostFirewall:
    """Inserts RULES when missing; idempotent, so it runs at start and before every up."""

    def __init__(self, config, iptables=_iptables):
        self.config = config
        self.iptables = iptables
        self.state = {"enabled": config.host_firewall, "enforced": False, "rules": [], "problems": []}

    async def ensure(self):
        if not self.config.host_firewall:
            self.state = {"enabled": False, "enforced": False, "rules": [], "problems": []}
            return self.state
        rules, problems = [], []
        # Labs that may route out (AGENT_ISOLATE_NETWORKS=false) still stay off the host
        for chain, rule in RULES if self.config.isolate_networks else RULES[:1]:
            text = " ".join([chain, *rule])
            code, _ = await self.iptables("-C", chain, *rule)
            if code != 0:
                code, err = await self.iptables("-I", chain, "1", *rule)
                if code != 0:
                    problems.append(f"{text}: {err or 'iptables failed'}")
                    continue
                LOGGER.info("Added host rule %s", text)
            rules.append(text)
        # VXLAN from the configured peers only, ahead of ufw/firewalld's own INPUT chains
        if self.config.vxlan_peers and self.config.vxlan_local:
            for peer in self.config.vxlan_peers:
                rule = ["-p", "udp", "-s", peer, "-d", self.config.vxlan_local, "--dport",
                        str(self.config.vxlan_port), "-j", "ACCEPT"]
                text = " ".join(["INPUT", *rule])
                code, _ = await self.iptables("-C", "INPUT", *rule)
                if code != 0:
                    code, err = await self.iptables("-I", "INPUT", "1", *rule)
                    if code != 0:
                        problems.append(f"{text}: {err or 'iptables failed'}")
                        continue
                    LOGGER.info("Added host rule %s", text)
                rules.append(text)
        if problems and problems != self.state.get("problems"):
            LOGGER.warning("Host isolation incomplete: %s", "; ".join(problems))
        self.state = {"enabled": True, "enforced": not problems, "rules": rules, "problems": problems}
        return self.state
