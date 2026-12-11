import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { signal } from '@angular/core';
import { AppInfoStore } from '../core/stores/app-info.store';
import { AuthDialogsService } from './auth-dialogs.service';
import { LandingComponent } from './landing.component';

describe('LandingComponent', () => {
  let fixture: ComponentFixture<LandingComponent>;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({
      imports: [LandingComponent],
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: AppInfoStore, useValue: { name: signal('Winter Range'), description: signal('Labs') } },
        { provide: AuthDialogsService, useValue: jasmine.createSpyObj('AuthDialogsService', ['signIn', 'register']) },
      ],
    });
    fixture = TestBed.createComponent(LandingComponent);
    http = TestBed.inject(HttpTestingController);
    fixture.detectChanges();
  });

  const buttons = () => [...(fixture.nativeElement as HTMLElement).querySelectorAll('.actions .btn')].map(b => b.textContent!.trim());
  const answer = (data: object | null) => {
    http.expectOne(request => request.url.endsWith('/application-info')).flush({ data });
    fixture.detectChanges();
  };

  it('offers Create an account once the server says anyone may sign up', () => {
    expect(buttons()).toEqual(['Sign in']);
    answer({ registrationOpen: true });
    expect(buttons()).toEqual(['Sign in', 'Create an account']);
  });

  it('offers only Sign in when sign-up is closed', () => {
    answer({ registrationOpen: false });
    expect(buttons()).toEqual(['Sign in']);
  });
});
