import { TestBed } from '@angular/core/testing';
import { ActivatedRouteSnapshot, Router, RouterStateSnapshot, UrlTree, provideRouter } from '@angular/router';
import { BehaviorSubject, firstValueFrom, of } from 'rxjs';
import { AppInitService, AppInitState } from '../services/app-init.service';
import { AppInitGuard } from './app-init.guard';

describe('AppInitGuard', () => {
  const state$ = new BehaviorSubject<AppInitState>('ready');

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideRouter([]), { provide: AppInitService, useValue: { initializationComplete$: of(true), state$ } }],
    });
  });

  const run = async () => {
    const result = await firstValueFrom(TestBed.inject(AppInitGuard).canActivate(
      {} as ActivatedRouteSnapshot, { url: '/labs/r1' } as RouterStateSnapshot));
    return result instanceof UrlTree ? TestBed.inject(Router).serializeUrl(result) : result;
  };

  it('lets the page open once the API has answered', async () => {
    state$.next('ready');
    expect(await run()).toBeTrue();
  });

  it('shows setup only when the API says it is needed', async () => {
    state$.next('setup');
    expect(await run()).toBe('/init');
  });

  it('waits for an unreachable server and remembers the page', async () => {
    state$.next('unreachable');
    expect(await run()).toBe('/init?next=%2Flabs%2Fr1');
  });
});
