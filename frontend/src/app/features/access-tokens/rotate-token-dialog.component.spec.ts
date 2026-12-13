import { TestBed } from '@angular/core/testing';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { MatDialogRef, MAT_DIALOG_DATA } from '@angular/material/dialog';
import { RotateTokenDialogComponent } from './rotate-token-dialog.component';
import { AccessToken, AccessTokenOptions } from '../../services/access-token.service';

const TOKEN: AccessToken = {
  id: '1', name: 'ci', displayPrefix: 'orbpat_abcd', scopes: [], createdAt: '2026-01-01T00:00:00Z',
  expiresAt: '2026-02-01T00:00:00Z', lastUsedAt: null, rotatedAt: null, status: 'ACTIVE',
};

function create(options: Partial<AccessTokenOptions> = {}, token: AccessToken = TOKEN) {
  const ref = jasmine.createSpyObj('MatDialogRef', ['close']);
  const full: AccessTokenOptions = {
    maxLifetimeDays: 365, defaultLifetimeDays: 30, maxPerUser: 20, unlimitedLifetimeAllowed: true,
    persistent: true, available: true, allowedScopes: [], ...options,
  };
  TestBed.configureTestingModule({
    imports: [RotateTokenDialogComponent, NoopAnimationsModule],
    providers: [{ provide: MatDialogRef, useValue: ref },
      { provide: MAT_DIALOG_DATA, useValue: { token, options: full } }],
  });
  const fixture = TestBed.createComponent(RotateTokenDialogComponent);
  fixture.detectChanges();
  return { fixture, ref, cmp: fixture.componentInstance };
}

describe('RotateTokenDialogComponent', () => {
  it('defaults to Keep current lifetime and sends an empty payload', () => {
    const { cmp, ref } = create();
    expect(cmp.mode).toBe('keep');
    cmp.confirm();
    expect(ref.close).toHaveBeenCalledWith({});
  });

  it('sends exactly expiresInDays for a day preset override', () => {
    const { cmp, ref } = create();
    cmp.mode = 'days';
    cmp.days = 90;
    cmp.confirm();
    expect(ref.close).toHaveBeenCalledWith({ expiresInDays: 90 });
  });

  it('sends exactly unlimited for the Never override', () => {
    const { cmp, ref } = create();
    cmp.mode = 'never';
    cmp.days = 90;
    cmp.confirm();
    expect(ref.close).toHaveBeenCalledWith({ unlimited: true });
  });

  it('disables Never with an explanation and never sends unlimited when the flag is off', async () => {
    const { fixture, cmp, ref } = create({ unlimitedLifetimeAllowed: false });
    await fixture.whenStable();
    const el = fixture.nativeElement as HTMLElement;
    expect((el.querySelector('[data-testid="mode-never"]') as HTMLInputElement).disabled).toBeTrue();
    expect(el.querySelector('[data-testid="never-hint"]')!.textContent).toContain('Not available');
    cmp.mode = 'never';
    cmp.confirm();
    expect(ref.close).toHaveBeenCalledWith({});
  });

  it('describes a never-expiring token as such under Keep current lifetime', () => {
    const { fixture } = create({}, { ...TOKEN, expiresAt: null });
    expect((fixture.nativeElement as HTMLElement).textContent).toContain('Never until revoked');
  });
});
