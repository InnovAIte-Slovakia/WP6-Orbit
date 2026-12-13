import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { AccessTokenService } from './access-token.service';

describe('AccessTokenService', () => {
  let service: AccessTokenService;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] });
    service = TestBed.inject(AccessTokenService);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  it('lists tokens', () => {
    service.list().subscribe(r => expect(r.length).toBe(1));
    http.expectOne({ method: 'GET', url: '/api/access-tokens' }).flush([{ id: 'a' }]);
  });

  it('loads options', () => {
    service.options().subscribe(r => expect(r.maxPerUser).toBe(20));
    http.expectOne({ method: 'GET', url: '/api/access-tokens/options' }).flush({ maxPerUser: 20 });
  });

  it('creates a token with name, scopes and lifetime', () => {
    service.create({ name: 'ci', scopes: ['manage:read'], expiresInDays: 30 }).subscribe();
    const req = http.expectOne({ method: 'POST', url: '/api/access-tokens' });
    expect(req.request.body).toEqual({ name: 'ci', scopes: ['manage:read'], expiresInDays: 30 });
    req.flush({});
  });

  it('rotates with and without a new lifetime', () => {
    service.rotate('abc').subscribe();
    expect(http.expectOne('/api/access-tokens/abc/rotate').request.body).toEqual({});
    service.rotate('abc', { expiresInDays: 10 }).subscribe();
    const second = http.expectOne('/api/access-tokens/abc/rotate');
    expect(second.request.body).toEqual({ expiresInDays: 10 });
    http.match(() => true).forEach(r => r.flush({}));
  });

  it('rotates with unlimited and never sends both lifetime fields', () => {
    service.rotate('abc', { unlimited: true, expiresInDays: 10 }).subscribe();
    service.create({ name: 'ci', scopes: [], unlimited: true, expiresInDays: 10 }).subscribe();
    const bodies = http.match(() => true).map(r => { r.flush({}); return r.request.body; });
    expect(bodies[0]).toEqual({ unlimited: true });
    expect(bodies[1]).toEqual({ name: 'ci', scopes: [], unlimited: true });
  });

  it('deletes a token and encodes the id', () => {
    let done = false;
    service.delete('a/b').subscribe(() => (done = true));
    http.expectOne({ method: 'DELETE', url: '/api/access-tokens/a%2Fb' }).flush(null);
    expect(done).toBeTrue();
  });
});
