import { Injectable } from '@angular/core';
import { HttpInterceptor, HttpRequest, HttpHandler, HttpEvent, HttpErrorResponse } from '@angular/common/http';
import { Observable, of, throwError } from 'rxjs';
import { catchError, switchMap } from 'rxjs/operators';
import { AuthService, RefreshOutcome } from '../auth.service';
import { EnvironmentService } from '../environment.service';

@Injectable()
export class AuthInterceptor implements HttpInterceptor {
  constructor(private authService: AuthService,
    private environmentService: EnvironmentService
  ) { }

  intercept(req: HttpRequest<any>, next: HttpHandler): Observable<HttpEvent<any>> {
    // CRITICAL: Skip if environment settings not loaded yet
    if (!this.environmentService.settings?.restUrl) {
      return next.handle(req);
    }

    // Skip adding auth header for auth endpoints
    if (this.isAuthEndpoint(req.url)) {
      return next.handle(req);
    }

    const accessToken = this.authService.getAccessToken();

    if (!accessToken) {
      return next.handle(req);
    }

    // A token about to run out is refreshed first; if the server cannot be reached the old one still goes
    const decodedToken = this.authService.decodeToken(accessToken);
    const ready$: Observable<RefreshOutcome> = decodedToken && this.authService.isTokenCloseToExpiry(decodedToken)
      ? this.authService.refreshSession()
      : of('ok');

    return ready$.pipe(switchMap(outcome => {
      const token = this.authService.getAccessToken();
      if (outcome === 'rejected' || !token) {
        return this.signOut(req);
      }
      return next.handle(this.addTokenHeader(req, token)).pipe(
        catchError((error: unknown) => {
          if (error instanceof HttpErrorResponse && error.status === 401) {
            return this.refreshAndRetry(req, next, token, error);
          }
          return throwError(() => error);
        })
      );
    }));
  }

  private addTokenHeader(request: HttpRequest<any>, token: string): HttpRequest<any> {
    return request.clone({
      headers: request.headers.set('Authorization', `Bearer ${token}`)
    });
  }

  // Signing in and refreshing use the cookie; the rest of /api/auth (password, sessions) needs the token.
  // Reading the app info and first-run setup are public; changing a setting under it needs the token.
  private isAuthEndpoint(url: string): boolean {
    return /\/api\/auth\/(login|register|refresh|logout)/.test(url) || /\/api\/application-info(\?|$)/.test(url);
  }

  /**
   * After a 401: refresh (or use a token another request already got) and send once more. Only a 401
   * on that retry, or a refresh the server turns down, signs out; any other error reaches the caller.
   */
  private refreshAndRetry(request: HttpRequest<any>, next: HttpHandler, sentWith: string,
    original: HttpErrorResponse): Observable<HttpEvent<any>> {
    const current = this.authService.getAccessToken();
    const refreshed$: Observable<RefreshOutcome> = current && current !== sentWith
      ? of('ok')
      : this.authService.refreshSession();

    return refreshed$.pipe(switchMap(outcome => {
      const token = this.authService.getAccessToken();
      if (outcome === 'rejected') {
        this.authService.logout();
        return throwError(() => original);
      }
      if (outcome !== 'ok' || !token) {
        return throwError(() => original);
      }
      return next.handle(this.addTokenHeader(request, token)).pipe(
        catchError((error: unknown) => {
          if (error instanceof HttpErrorResponse && error.status === 401) {
            this.authService.logout();
          }
          return throwError(() => error);
        })
      );
    }));
  }

  private signOut(request: HttpRequest<any>): Observable<never> {
    this.authService.logout();
    return throwError(() => new HttpErrorResponse({ status: 401, statusText: 'Unauthorized', url: request.url }));
  }
}
