import { TestBed, fakeAsync, tick } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, TestRequest, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideRouter } from '@angular/router';
import { AuthService, RefreshOutcome } from './auth.service';
import { EnvironmentService } from './environment.service';

const HINT = 'amaterasu.signedIn';

function token(secondsLeft: number): string {
  const body = btoa(JSON.stringify({ sub: 'u1', roles: 'MEMBER', exp: Math.floor(Date.now() / 1000) + secondsLeft }));
  return `e30.${body}.sig`;
}

describe('AuthService session refresh', () => {
  let auth: AuthService;
  let http: HttpTestingController;
  let storageEvents: string[];
  const removeItem = localStorage.removeItem.bind(localStorage);

  beforeEach(() => {
    localStorage.setItem(HINT, '1');
    storageEvents = [];
    spyOn(localStorage, 'removeItem').and.callFake((key: string) => {
      storageEvents.push(key);
      removeItem(key);
    });
    TestBed.configureTestingModule({
      providers: [
        provideRouter([]),
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: EnvironmentService, useValue: { settings: { restUrl: '/api' } } },
      ],
    });
    auth = TestBed.inject(AuthService);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => {
    removeItem(HINT);
  });

  const refreshCall = (): TestRequest => http.expectOne('/api/auth/refresh');
  const grant = (request: TestRequest, secondsLeft = 900) =>
    request.flush({ data: { accessToken: token(secondsLeft), user: { id: 'u1', username: 'jmorales' } } });
  const fail = (request: TestRequest, status: number) =>
    status === 0
      ? request.error(new ProgressEvent('error'), { status: 0, statusText: '' })
      : request.flush({ message: 'nope' }, { status, statusText: 'x' });

  for (const status of [0, 429, 500, 502, 503, 504]) {
    it(`keeps the session when the refresh fails with ${status}`, () => {
      let outcome: RefreshOutcome | undefined;
      auth.refreshSession().subscribe(value => (outcome = value));
      fail(refreshCall(), status);
      expect(outcome).toBe('unreachable');
      expect(localStorage.getItem(HINT)).toBe('1');
      expect(storageEvents).not.toContain(HINT);
    });
  }

  for (const status of [401, 403]) {
    it(`ends the session when the server turns the refresh down with ${status}`, () => {
      let outcome: RefreshOutcome | undefined;
      auth.refreshSession().subscribe(value => (outcome = value));
      fail(refreshCall(), status);
      expect(outcome).toBe('rejected');
      expect(localStorage.getItem(HINT)).toBeNull();
      expect(auth.getAccessToken()).toBeNull();
    });
  }

  it('keeps the access token it has through an outage', () => {
    auth.refreshSession().subscribe();
    grant(refreshCall(), 60);
    const before = auth.getAccessToken();
    auth.refreshSession().subscribe();
    fail(refreshCall(), 502);
    expect(auth.getAccessToken()).toBe(before);
    expect(auth.getUser()?.id).toBe('u1');
  });

  it('shares one refresh between callers', () => {
    const outcomes: RefreshOutcome[] = [];
    auth.refreshSession().subscribe(value => outcomes.push(value));
    auth.refreshSession().subscribe(value => outcomes.push(value));
    auth.performTokenRefresh().subscribe();
    grant(refreshCall());
    expect(outcomes).toEqual(['ok', 'ok']);
    expect(auth.getAccessToken()).toBeTruthy();
  });

  it('finishes a refresh whose caller went away, and can refresh again after', () => {
    const subscription = auth.refreshSession().subscribe();
    const request = refreshCall();
    subscription.unsubscribe();
    expect(request.cancelled).toBeFalse();
    grant(request);
    expect(auth.getAccessToken()).toBeTruthy();

    auth.refreshSession().subscribe();
    grant(refreshCall());
    http.verify();
  });

  it('tries again by itself after an outage', fakeAsync(() => {
    auth.refreshSession().subscribe();
    fail(refreshCall(), 503);
    tick(2000);
    grant(refreshCall());
    expect(auth.getAccessToken()).toBeTruthy();
    tick(60000);
    http.verify();
    auth.ngOnDestroy();
  }));

  it('waits out an outage when restoring the session after a reload', fakeAsync(() => {
    let signedIn: boolean | undefined;
    auth.isAuthenticated().subscribe(value => (signedIn = value));
    fail(refreshCall(), 502);
    expect(signedIn).toBeUndefined();
    tick(2000);
    // The background retry and the waiting caller share the same request
    grant(refreshCall());
    expect(signedIn).toBeTrue();
    auth.ngOnDestroy();
  }));

  it('answers false at once when the server says the session is over', () => {
    let signedIn: boolean | undefined;
    auth.isAuthenticated().subscribe(value => (signedIn = value));
    fail(refreshCall(), 401);
    expect(signedIn).toBeFalse();
  });
});
