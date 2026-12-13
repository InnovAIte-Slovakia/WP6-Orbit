import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideRouter, Router } from '@angular/router';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { HomeComponent } from './home.component';
import { LlmTaskService } from '../../services/llm-task.service';
import { AuthFetchService, LLM_PERMISSION_MESSAGE } from '../../services/auth-fetch.service';

describe('HomeComponent.analyzeCard failure handling', () => {
  let cmp: HomeComponent;
  let http: HttpTestingController;
  let authFetch: jasmine.SpyObj<AuthFetchService>;
  let tasks: jasmine.SpyObj<LlmTaskService>;
  let navigate: jasmine.Spy;
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const card: any = { sourceName: 'svc', labels: { service_name: 'svc' }, state: 'UP', vitality: 90 };
  const url = () => (r: { url: string }) => r.url.startsWith('/api/monitoring/loki/logs-for-app');

  beforeEach(() => {
    authFetch = jasmine.createSpyObj<AuthFetchService>('AuthFetchService', ['isLoginRequired', 'login']);
    authFetch.isLoginRequired.and.callFake(s => s === 401);
    tasks = jasmine.createSpyObj<LlmTaskService>('LlmTaskService', ['submit']);
    TestBed.configureTestingModule({
      imports: [HomeComponent, NoopAnimationsModule],
      providers: [
        provideHttpClient(), provideHttpClientTesting(), provideRouter([]),
        { provide: AuthFetchService, useValue: authFetch },
        { provide: LlmTaskService, useValue: tasks },
      ],
    });
    cmp = TestBed.createComponent(HomeComponent).componentInstance; // ngOnInit not run (no detectChanges)
    http = TestBed.inject(HttpTestingController);
    navigate = spyOn(TestBed.inject(Router), 'navigate');
  });

  it('401: silent login, no fallback submission, no navigation', () => {
    cmp.analyzeCard(card);
    http.expectOne(url()).flush('', { status: 401, statusText: 'Unauthorized' });
    expect(authFetch.login).toHaveBeenCalledTimes(1);
    expect(tasks.submit).not.toHaveBeenCalled();
    expect(navigate).not.toHaveBeenCalled();
    expect(cmp.analyzeErrors.has('svc')).toBeFalse();
  });

  it('403: inline permission message, no submission, no navigation, no login', () => {
    cmp.analyzeCard(card);
    http.expectOne(url()).flush('', { status: 403, statusText: 'Forbidden' });
    expect(cmp.analyzeErrors.get('svc')).toBe(LLM_PERMISSION_MESSAGE);
    expect(authFetch.login).not.toHaveBeenCalled();
    expect(tasks.submit).not.toHaveBeenCalled();
    expect(navigate).not.toHaveBeenCalled();
  });

  it('5xx: keeps the (Loki fetch failed) fallback submission and navigation', () => {
    spyOn(console, 'error');
    cmp.analyzeCard(card);
    http.expectOne(url()).flush('', { status: 500, statusText: 'Server Error' });
    expect(tasks.submit).toHaveBeenCalledTimes(1);
    expect(tasks.submit.calls.mostRecent().args[2]).toContain('(Loki fetch failed)');
    expect(navigate).toHaveBeenCalledWith(['/llm-requests']);
    expect(authFetch.login).not.toHaveBeenCalled();
  });
});
