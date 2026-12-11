import { Injectable } from '@angular/core';
import { HttpClient } from '@angular/common/http';

export interface EnvironmentSettings {
  production: boolean;
  host: string;
  baseUrl: string;
  restUrl: string;
  baseEndPoint: string;
  websocketUrl: string;
  /** Turns on developer pages such as /dev/code. */
  devTools?: boolean;
}
@Injectable({
  providedIn: 'root',
})
export class EnvironmentService {
  constructor(private http: HttpClient) { }

  configUrl = 'assets/environment/app.config.json';
  private configSettings: EnvironmentSettings | undefined = undefined;

  get settings() {
    return this.configSettings;
  }

  /** Retries until the settings arrive (a flaky network right after index.html), so the app never hangs. */
  public load(retryMs = [1000, 2000, 5000, 10000]): Promise<any> {
    return new Promise(resolve => {
      let attempt = 0;
      const fetch = () => {
        this.http.get<EnvironmentSettings>(this.configUrl).subscribe({
          next: (response: EnvironmentSettings) => {
            this.configSettings = response;
            resolve(true);
          },
          error: (err: unknown) => {
            console.error('Could not load the environment settings', err);
            setTimeout(fetch, retryMs[Math.min(attempt++, retryMs.length - 1)]);
          },
        });
      };
      fetch();
    });
  }
}
