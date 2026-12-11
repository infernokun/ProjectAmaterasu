import { TestBed, fakeAsync, tick } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';

import { AppInitService } from './app-init.service';
import { EnvironmentService } from './environment.service';

describe('AppInitService', () => {
  let service: AppInitService;
  let http: HttpTestingController;
  const environment = { settings: { restUrl: '/api' } } as EnvironmentService;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideHttpClient(), provideHttpClientTesting(), { provide: EnvironmentService, useValue: environment }],
    });
    service = TestBed.inject(AppInitService);
    http = TestBed.inject(HttpTestingController);
  });

  it('asks for setup only when the API answers without app info', () => {
    service.load(environment);
    http.expectOne('/api/application-info').flush({ data: null });
    expect(service.state$.value).toBe('setup');
  });

  it('says the server is unreachable on an error, and recovers by itself', fakeAsync(() => {
    service.load(environment);
    http.expectOne('/api/application-info').flush({}, { status: 502, statusText: 'Bad Gateway' });
    expect(service.state$.value).toBe('unreachable');
    let initialized = false;
    service.isInitialized().subscribe(value => (initialized = value));
    expect(initialized).toBeFalse();

    tick(5000);
    http.expectOne('/api/application-info').flush({ data: { name: 'Winter Range' } });
    expect(service.state$.value).toBe('ready');
    expect(initialized).toBeTrue();
  }));
});
