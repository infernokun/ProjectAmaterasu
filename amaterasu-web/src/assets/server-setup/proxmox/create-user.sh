#!/bin/sh
# Run as root on a Proxmox node (or once per cluster): the Amaterasu app's user, roles, permissions
# and API token. The roles hold exactly the privileges the app checks (ProxmoxService readPrivileges
# and deployPrivileges), one role per path. A test in amaterasu-rest keeps this file in step with them.
set -eu

# CHANGE-ME: the node name as Proxmox shows it (Datacenter > the node; also `hostname`)
NODE=pve
APP_USER=amaterasu@pve
TOKEN_ID=app

pveum user add "$APP_USER" --comment "Amaterasu app"
pveum role add AmaterasuVMs --privs "VM.Audit VM.Clone VM.Allocate VM.Config.Network VM.Config.Options VM.Config.Cloudinit VM.PowerMgmt VM.Console"
pveum role add AmaterasuStorage --privs "Datastore.AllocateSpace"
pveum role add AmaterasuNode --privs "Sys.Audit Sys.Modify"
# Proxmox 8 and later: NICs on the per-copy lab bridges. On Proxmox 7 leave out this role and its ACL
pveum role add AmaterasuBridges --privs "SDN.Use"
pveum acl modify /vms --users "$APP_USER" --roles AmaterasuVMs
pveum acl modify /storage --users "$APP_USER" --roles AmaterasuStorage
pveum acl modify "/nodes/$NODE" --users "$APP_USER" --roles AmaterasuNode
pveum acl modify /sdn/zones/localnetwork --users "$APP_USER" --roles AmaterasuBridges

# Privilege separation off: the token has exactly the user's permissions above.
# The secret is shown once; paste it in Admin > Servers as amaterasu@pve!app=<value>.
pveum user token add "$APP_USER" "$TOKEN_ID" --privsep 0 --comment "Amaterasu app"
