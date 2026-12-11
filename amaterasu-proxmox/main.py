import os
import time

import requests
import urllib3
from dotenv import load_dotenv

# Suppress InsecureRequestWarning
urllib3.disable_warnings(urllib3.exceptions.InsecureRequestWarning)

# Proxmox API details
load_dotenv()
PROXMOX_HOST = os.getenv("PROXMOX_HOST", "https://10.0.0.250:8006")
TOKEN_ID = os.getenv("TOKEN_ID")
TOKEN_SECRET = os.getenv("TOKEN_SECRET")
HEADERS = {
    "Authorization": f"PVEAPIToken={TOKEN_ID}={TOKEN_SECRET}",
    "Content-Type": "application/json",
}
NODE = os.getenv("PROXMOX_NODE", "inferno")
TEAM_ID = os.getenv("TEAM_ID", "185CPT")


def clone_vm(source_vmid: int, new_vmid: int, name: str, description: str):
    """Clones a VM in Proxmox."""
    url = f"{PROXMOX_HOST}/api2/json/nodes/{NODE}/qemu/{source_vmid}/clone"
    payload = {"newid": new_vmid, "name": name, "description": description}

    response = requests.post(url, json=payload, headers=HEADERS, verify=False)
    if response.status_code == 200:
        print(f"VM {name} cloned successfully:", response.json())
        return True
    else:
        print(f"Error cloning VM {name}:", response.text)
        return False


def start_vm(vmid: int):
    """Starts a VM in Proxmox."""
    url = f"{PROXMOX_HOST}/api2/json/nodes/{NODE}/qemu/{vmid}/status/start"
    payload = {"vmid": vmid, "node": NODE}

    response = requests.post(url, headers=HEADERS, json=payload, verify=False)

    if response.status_code == 200:
        print(f"VM {vmid} started successfully:", response.json())
        return True
    else:
        print(f"Error starting VM {vmid}:", response.text)
        return False


def stop_vm(vmid: int):
    """Stops a VM in Proxmox."""
    url = f"{PROXMOX_HOST}/api2/json/nodes/{NODE}/qemu/{vmid}/status/stop"

    payload = {"node": NODE, "vmid": vmid}
    response = requests.post(url, headers=HEADERS, json=payload, verify=False)
    if response.status_code == 200:
        print(f"VM {vmid} stopped successfully:", response.json())
        return True
    else:
        print(f"Error stopping VM {vmid}:", response.text)
        return False


def delete_vm(vmid: int):
    """Deletes a VM in Proxmox."""
    url = f"{PROXMOX_HOST}/api2/json/nodes/{NODE}/qemu/{vmid}"
    response = requests.delete(url, headers=HEADERS, verify=False)

    if response.status_code == 200:
        print(f"VM {vmid} deleted successfully:", response.json())
        return True
    else:
        print(
            f"Error deleting VM {vmid} (Status {response.status_code}):", response.text
        )
        return False


def get_vms():
    url = f"{PROXMOX_HOST}/api2/json/nodes/{NODE}/qemu"
    response = requests.get(url, headers=HEADERS, verify=False)
    response.raise_for_status()
    return response.json()


def get_vm(vmid):
    url = f"{PROXMOX_HOST}/api2/json/nodes/{NODE}/qemu/{vmid}/status/current"
    response = requests.get(url, headers=HEADERS, verify=False)
    if response.status_code == 200:
        return response.json()
    print(f"Request to {url} failed ({response.status_code}):", response.text)
    return None


# A lab copy's clones carry this line in their description, naming the copy they belong to
COPY_MARK = "amaterasu-copy:"


def is_lab_copy(config: dict) -> bool:
    description = str((config or {}).get("description") or "")
    return any(line.strip().startswith(COPY_MARK) for line in description.splitlines())


def quick_delete_targets(vms: list, configs: dict, ids=None, lab_copies=False):
    """The VMs --quick-delete may stop and delete, and the ids it refuses with the reason.

    Templates are never chosen. Either exactly the ids asked for, or (with lab_copies) every VM whose
    config marks it as a lab copy's clone; configs maps vmid to that VM's config."""
    by_id = {vm["vmid"]: vm for vm in vms}
    targets, refused = [], []
    if ids:
        for vmid in ids:
            vm = by_id.get(vmid)
            if vm is None:
                refused.append((vmid, "no such VM"))
            elif vm.get("template"):
                refused.append((vmid, "a template"))
            else:
                targets.append(vm)
    elif lab_copies:
        targets = [vm for vm in vms if not vm.get("template") and is_lab_copy(configs.get(vm["vmid"]))]
    return targets, refused


def get_vm_config(vmid: int):
    url = f"{PROXMOX_HOST}/api2/json/nodes/{NODE}/qemu/{vmid}/config"
    response = requests.get(url, headers=HEADERS, verify=False)
    if response.status_code == 200:
        return response.json()
    print(f"Request to {url} failed ({response.status_code}):", response.text)
    return None


def get_node_networks():
    url = f"{PROXMOX_HOST}/api2/json/nodes/{NODE}/network"
    response = requests.get(url, headers=HEADERS, verify=False)
    if response.status_code == 200:
        return response.json()
    print(f"Request to {url} failed ({response.status_code}):", response.text)
    return None


def qemu(vmid):
    url = f"{PROXMOX_HOST}/api2/json/nodes/{NODE}/qemu/{vmid}/agent/ping"
    response = requests.get(url, headers=HEADERS, verify=False)
    if response.status_code == 200:
        return response.json()
    print(f"Request to {url} failed ({response.status_code}):", response.text)
    return None


def main():
    """Manages the VM lifecycle: clone -> start -> stop -> delete."""
    lab = {102: "lab1-windows", 104: "lab1-kali", 105: "lab1-dvwa", 106: "lab1-vyos"}

    INIT_ID = 500

    for vmid, vmname in lab.items():
        new_vmid = INIT_ID
        new_name = f"{TEAM_ID}-{vmname}"

        print(f"Cloning {new_name}...")

        if clone_vm(vmid, new_vmid, new_name, f"{vmname} for {TEAM_ID}"):
            print(f"Success for {TEAM_ID} on {new_name} ({new_vmid})")

            time.sleep(10)  # Wait 10 seconds before starting

            print(f"Starting {new_name}...")
            if start_vm(new_vmid):
                time.sleep(10)  # Wait 10 seconds before stopping

                print(f"Stopping {new_name}...")
                if stop_vm(new_vmid):
                    time.sleep(10)  # Wait 10 seconds before deleting

                    print(f"Deleting {new_name}...")
                    delete_vm(new_vmid)
            INIT_ID += 1


def quick_delete(x):
    for y in x:
        stop_vm(y)
    for y in x:
        delete_vm(y)


def parse_ids(text: str) -> list:
    return [int(part) for part in text.replace(" ", ",").split(",") if part.strip()]


if __name__ == "__main__":
    # quick_delete stops and deletes VMs, so it only runs on an explicit list or on marked lab copies,
    # never on templates, and asks first
    import argparse

    parser = argparse.ArgumentParser(description="Proxmox lab helper (experimental)")
    parser.add_argument(
        "--quick-delete",
        action="store_true",
        help="Stop and DELETE the VMs chosen with --ids or --lab-copies (DESTRUCTIVE). Templates are never touched.",
    )
    parser.add_argument("--ids", type=parse_ids, help="With --quick-delete: these VM ids, e.g. 105,106")
    parser.add_argument(
        "--lab-copies",
        action="store_true",
        help="With --quick-delete: every VM Amaterasu cloned for a lab copy (its description has the copy mark)",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="With --quick-delete, only print the VMs that would be deleted.",
    )
    args = parser.parse_args()

    if args.quick_delete:
        if bool(args.ids) == bool(args.lab_copies):
            parser.error("--quick-delete needs either --ids or --lab-copies")
        vms = get_vms()["data"]
        configs = {}
        if args.lab_copies:
            for vm in vms:
                if not vm.get("template"):
                    configs[vm["vmid"]] = (get_vm_config(vm["vmid"]) or {}).get("data") or {}
        targets, refused = quick_delete_targets(vms, configs, ids=args.ids, lab_copies=args.lab_copies)
        for vmid, reason in refused:
            print(f"Skipping {vmid}: {reason}")
        for vm in targets:
            print(f"  {vm['vmid']:>6}  {vm.get('status', '?'):<8}  {vm.get('name', '')}")
        ids = [vm["vmid"] for vm in targets]
        if not ids:
            print("No VMs to delete.")
        elif args.dry_run:
            print("Dry run: no VMs were stopped or deleted.")
        else:
            confirm = input(f"About to STOP and DELETE {len(ids)} VM(s): {ids}. Type 'yes' to proceed: ")
            if confirm.strip().lower() == "yes":
                quick_delete(ids)
            else:
                print("Aborted.")
    else:
        print("Nothing to do. Pass --quick-delete with --ids or --lab-copies (optionally with --dry-run) to act.")
