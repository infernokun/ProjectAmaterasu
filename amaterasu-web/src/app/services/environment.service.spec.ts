import { TestBed, fakeAsync, tick } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';

import { EnvironmentService } from './environment.service';

describe('EnvironmentService', () => {
  let service: EnvironmentService;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] });
    service = TestBed.inject(EnvironmentService);
    http = TestBed.inject(HttpTestingController);
    spyOn(console, 'error');
  });

  it('keeps trying when the settings fail to load, then resolves', fakeAsync(() => {
    let done = false;
    service.load([1000]).then(() => (done = true));
    http.expectOne(service.configUrl).error(new ProgressEvent('error'), { status: 0 });
    tick(1000);
    http.expectOne(service.configUrl).flush({ restUrl: '/api' });
    tick();
    expect(done).toBeTrue();
    expect(service.settings?.restUrl).toBe('/api');
  }));
});
