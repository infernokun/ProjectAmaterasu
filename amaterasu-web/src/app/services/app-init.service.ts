import { HttpClient } from "@angular/common/http";
import { Injectable } from "@angular/core";
import { BehaviorSubject, map, Observable, ReplaySubject } from "rxjs";
import { ApiResponse } from "../models/api-response.model";
import { ApplicationInfo } from "../models/application-info.model";
import { EnvironmentService } from "./environment.service";
import { BaseService } from "./base.service";

/** loading: first answer pending; setup: the API says it has no app info yet; unreachable: no usable answer. */
export type AppInitState = 'loading' | 'ready' | 'setup' | 'unreachable';

const RETRY_MS = 5000;

@Injectable({
  providedIn: 'root'
})
export class AppInitService extends BaseService {
  private hasLoadedInfo = false;
  private retryTimer?: ReturnType<typeof setTimeout>;
  readonly state$ = new BehaviorSubject<AppInitState>('loading');
  private initializationCompleteSubject = new ReplaySubject<boolean>(1);
  public initializationComplete$ = this.initializationCompleteSubject.asObservable();

  initializedSubject$: BehaviorSubject<boolean> = new BehaviorSubject<boolean>(false);
  initialized$: Observable<boolean> = this.initializedSubject$.asObservable();
  applicationInfo$: BehaviorSubject<ApplicationInfo> = new BehaviorSubject<ApplicationInfo>(new ApplicationInfo({}));

  constructor(protected httpClient: HttpClient, private environmentService: EnvironmentService) {
    super(httpClient);
  }

  isInitialized(): Observable<boolean> {
    return this.initialized$;
  }

  getApplicationInfo(): Observable<ApplicationInfo> {
    return this.applicationInfo$.asObservable();
  }

  initializationCheck(): Observable<ApplicationInfo> {
    return this.get<ApiResponse<ApplicationInfo>>(this.environmentService.settings?.restUrl + '/application-info').pipe(
      map((response: ApiResponse<ApplicationInfo>) => new ApplicationInfo(response.data))
    );
  }

  load(environmentService: EnvironmentService): void {
    // Skip loading if we've already done it
    if (this.hasLoadedInfo) {
      return;
    }
    this.hasLoadedInfo = true; // Mark as loaded before the request to prevent race conditions
    this.fetch(environmentService.settings?.restUrl + '/application-info');
  }

  // Only a 200 without app info means first-run setup; errors keep retrying until the API answers
  private fetch(url: string): void {
    clearTimeout(this.retryTimer);
    this.get<ApiResponse<ApplicationInfo>>(url).subscribe({
      next: (response: ApiResponse<ApplicationInfo>) => {
        if (response && response.data) {
          this.applicationInfo$.next(new ApplicationInfo(response.data));
          this.initializedSubject$.next(true);
          this.state$.next('ready');
        } else {
          this.initializedSubject$.next(false);
          this.state$.next('setup');
        }
        this.complete();
      },
      error: () => {
        this.state$.next('unreachable');
        this.complete();
        this.retryTimer = setTimeout(() => this.fetch(url), RETRY_MS);
      },
    });
  }

  private complete(): void {
    this.initializationCompleteSubject.next(true);
    this.initializationCompleteSubject.complete();
  }

  /** Asks again now, e.g. from a "Try again" button. */
  retryNow(): void {
    if (this.state$.value === 'unreachable' && this.hasLoadedInfo) {
      this.fetch(this.environmentService.settings?.restUrl + '/application-info');
    }
  }

  createApplicationInfo(applicationInfo: ApplicationInfo): Observable<ApiResponse<ApplicationInfo>> {
    return this.post<ApiResponse<ApplicationInfo>>(this.environmentService.settings?.restUrl + '/application-info', applicationInfo);
  }

  setInitialized(value: boolean): void {
    this.initializedSubject$.next(value);
    if (value) this.state$.next('ready');
  }
}
