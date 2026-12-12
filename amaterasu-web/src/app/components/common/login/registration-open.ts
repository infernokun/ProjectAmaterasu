import { HttpClient } from '@angular/common/http';
import { Signal, inject } from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { catchError, map, of } from 'rxjs';
import { EnvironmentService } from '../../../services/environment.service';

/**
 * Whether people may create their own accounts, as the server's application info says; `whileUnknown` until it
 * answers (and when it cannot be read): a form stays usable, a link to it stays hidden.
 */
export function registrationOpen(whileUnknown = true): Signal<boolean> {
  const http = inject(HttpClient);
  const environment = inject(EnvironmentService);
  return toSignal(
    http.get<{ data?: { registrationOpen?: boolean } | null }>(`${environment.settings?.restUrl}/application-info`).pipe(
      map(response => response?.data?.registrationOpen !== false),
      catchError(() => of(whileUnknown)),
    ),
    { initialValue: whileUnknown },
  );
}
