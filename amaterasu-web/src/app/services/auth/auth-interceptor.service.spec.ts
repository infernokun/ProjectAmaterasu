import { TestBed } from '@angular/core/testing';
import { HttpErrorResponse, HttpEvent, HttpHandler, HttpRequest, HttpResponse, provideHttpClient } from '@angular/common/http';
import { provideHttpClientTesting } from '@angular/common/http/testing';
import { Observable, of, throwError } from 'rxjs';

import { AuthService, RefreshOutcome } from '../auth.service';
import { EnvironmentService } from '../environment.service';
import { AuthInterceptor } from './auth-interceptor.service';

describe('AuthInterceptorService', () => {
  let service: AuthInterceptor;
  let current: string | null;
  let closeToExpiry: boolean;
  let refreshOutcome: RefreshOutcome;
  let auth: {
    getAccessToken: () => string | null;
    decodeToken: () => object;
    isTokenCloseToExpiry: () => boolean;
    refreshSession: jasmine.Spy;
    logout: jasmine.Spy;
  };

  beforeEach(() => {
    current = 'token-1';
    closeToExpiry = false;
    refreshOutcome = 'ok';
    auth = {
      getAccessToken: () => current,
      decodeToken: () => ({}),
      isTokenCloseToExpiry: () => closeToExpiry,
      refreshSession: jasmine.createSpy('refreshSession').and.callFake(() => {
        if (refreshOutcome === 'ok') current = 'token-2';
        if (refreshOutcome === 'rejected') current = null;
        return of(refreshOutcome);
      }),
      logout: jasmine.createSpy('logout'),
    };
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        AuthInterceptor,
        { provide: AuthService, useValue: auth },
        { provide: EnvironmentService, useValue: { settings: { restUrl: '/api' } } },
      ]
    });
    service = TestBed.inject(AuthInterceptor);
  });

  function headerFor(method: string, url: string): string | null {
    let sent: HttpRequest<unknown> | undefined;
    const next: HttpHandler = { handle: req => { sent = req; return of(new HttpResponse()); } };
    service.intercept(new HttpRequest(method, url, null), next).subscribe();
    return sent!.headers.get('Authorization');
  }

  const failure = (status: number) => new HttpErrorResponse({ status, url: '/api/labs' });

  /** Answers each send with the next of `answers` (a status to fail with, or 200). */
  function send(...answers: number[]): { sent: string[]; error?: unknown; ok: boolean } {
    const result = { sent: [] as string[], error: undefined as unknown, ok: false };
    const next: HttpHandler = {
      handle: (req): Observable<HttpEvent<unknown>> => {
        result.sent.push(req.headers.get('Authorization') ?? '');
        const status = answers.shift() ?? 200;
        return status === 200 ? of(new HttpResponse({ status })) : throwError(() => failure(status));
      },
    };
    service.intercept(new HttpRequest('GET', '/api/labs'), next).subscribe({
      next: () => (result.ok = true),
      error: error => (result.error = error),
    });
    return result;
  }

  it('leaves the token off sign in and the public app info, and sends it everywhere else', () => {
    expect(headerFor('POST', '/api/auth/login')).toBeNull();
    expect(headerFor('GET', '/api/application-info')).toBeNull();
    expect(headerFor('POST', '/api/application-info')).toBeNull();
    expect(headerFor('PUT', '/api/user/team/bulk')).toBe('Bearer token-1');
    expect(headerFor('GET', '/api/labs')).toBe('Bearer token-1');
  });

  it('refreshes after a 401 and sends again with the new token', () => {
    const result = send(401, 200);
    expect(result.sent).toEqual(['Bearer token-1', 'Bearer token-2']);
    expect(result.ok).toBeTrue();
    expect(auth.logout).not.toHaveBeenCalled();
  });

  for (const status of [0, 403, 404, 409, 500, 504]) {
    it(`passes a ${status} on the retried request to the caller without signing out`, () => {
      const result = send(401, status);
      expect((result.error as HttpErrorResponse).status).toBe(status);
      expect(auth.logout).not.toHaveBeenCalled();
    });
  }

  it('signs out when the retried request is refused with a 401 again', () => {
    const result = send(401, 401);
    expect((result.error as HttpErrorResponse).status).toBe(401);
    expect(auth.logout).toHaveBeenCalledTimes(1);
  });

  it('signs out when the server turns the refresh down', () => {
    refreshOutcome = 'rejected';
    const result = send(401);
    expect((result.error as HttpErrorResponse).status).toBe(401);
    expect(auth.logout).toHaveBeenCalledTimes(1);
  });

  it('keeps the session when the refresh cannot reach the server, and the request just fails', () => {
    refreshOutcome = 'unreachable';
    const result = send(401);
    expect((result.error as HttpErrorResponse).status).toBe(401);
    expect(result.sent.length).toBe(1);
    expect(auth.logout).not.toHaveBeenCalled();
  });

  it('uses a token another request already got instead of refreshing again', () => {
    const next: HttpHandler = {
      handle: req => {
        if (req.headers.get('Authorization') === 'Bearer token-1') {
          current = 'token-3';
          return throwError(() => failure(401));
        }
        return of(new HttpResponse({ status: 200 }));
      },
    };
    let ok = false;
    service.intercept(new HttpRequest('GET', '/api/labs'), next).subscribe(() => (ok = true));
    expect(ok).toBeTrue();
    expect(auth.refreshSession).not.toHaveBeenCalled();
  });

  it('refreshes a token about to run out before sending', () => {
    closeToExpiry = true;
    const result = send(200);
    expect(auth.refreshSession).toHaveBeenCalledTimes(1);
    expect(result.sent).toEqual(['Bearer token-2']);
  });

  it('sends with the old token when a refresh before expiry cannot reach the server', () => {
    closeToExpiry = true;
    refreshOutcome = 'unreachable';
    const result = send(200);
    expect(result.sent).toEqual(['Bearer token-1']);
    expect(result.ok).toBeTrue();
    expect(auth.logout).not.toHaveBeenCalled();
  });

  it('passes errors on a request sent after an early refresh straight through', () => {
    closeToExpiry = true;
    const result = send(404);
    expect((result.error as HttpErrorResponse).status).toBe(404);
    expect(auth.logout).not.toHaveBeenCalled();
  });
});
