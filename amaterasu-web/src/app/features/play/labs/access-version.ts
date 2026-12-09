import { InjectionToken, Signal } from '@angular/core';

/** Bumps when the viewer's copy changed on the server, so a login shown from it is read again. */
export const ACCESS_VERSION = new InjectionToken<Signal<number>>('ACCESS_VERSION');
