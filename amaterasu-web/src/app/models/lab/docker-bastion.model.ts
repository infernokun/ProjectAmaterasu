/** A Docker copy's bastion as the agent published it: the service, where players SSH to, and its login. */
export interface DockerBastion {
  name: string;
  accessAddress?: string | null;
  accessPort?: number | null;
  /** The lab networks the bastion joins, comma separated. */
  labSubnet?: string | null;
  username?: string | null;
}
