import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideRouter } from '@angular/router';
import { MatDialogRef } from '@angular/material/dialog';
import { LoginComponent } from './login.component';

describe('LoginComponent', () => {
  let component: LoginComponent;
  let fixture: ComponentFixture<LoginComponent>;

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [LoginComponent],
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        provideRouter([]),
        { provide: MatDialogRef, useValue: { close: jasmine.createSpy('close') } }
      ]
    }).compileComponents();

    fixture = TestBed.createComponent(LoginComponent);
    component = fixture.componentInstance;
    fixture.detectChanges();
  });

  it('should create', () => {
    expect(component).toBeTruthy();
  });

  it('links to Create one only while the server lets people sign up', () => {
    const element: HTMLElement = fixture.nativeElement;
    expect(element.querySelector('.switch .linkbtn')).toBeNull();
    TestBed.inject(HttpTestingController).expectOne(request => request.url.endsWith('/application-info'))
      .flush({ data: { registrationOpen: true } });
    fixture.detectChanges();
    expect(element.querySelector('.switch .linkbtn')!.textContent).toContain('Create one');
  });

  it('hides Create one when sign-up is closed', () => {
    TestBed.inject(HttpTestingController).expectOne(request => request.url.endsWith('/application-info'))
      .flush({ data: { registrationOpen: false } });
    fixture.detectChanges();
    expect((fixture.nativeElement as HTMLElement).querySelector('.switch .linkbtn')).toBeNull();
    expect((fixture.nativeElement as HTMLElement).querySelector('.switch')!.textContent).toContain('Ask your instructor');
  });
});
