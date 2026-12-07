export class DockerServiceInfo {
  name: string = 'unknown';
  state: string = 'unknown';
  /** Compose service name; logs and restarts take it. */
  service?: string;
  image?: string;
  ports: string[] = [];
  volumes: Map<string, string>[] = [];
  ipAddresses: string[] = [];
  networks: string[] = [];
  /** healthy, unhealthy or starting when the service has a health check. */
  health?: string | null;

  constructor(serverResult?: any) {
    if (serverResult) {
      this.name = serverResult.name;
      this.state = serverResult.state;
      this.health = serverResult.health ?? null;
      this.service = serverResult.service ?? undefined;
      this.image = serverResult.image ?? undefined;
      this.ports = serverResult.ports;
      this.volumes = serverResult.volumes;
      this.ipAddresses = serverResult.ipAddresses;
      this.networks = serverResult.networks;
    }
  }
}
