import { TestBed } from '@angular/core/testing';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { MatDialogRef, MAT_DIALOG_DATA } from '@angular/material/dialog';
import { CreateTokenDialogComponent } from './create-token-dialog.component';
import { AccessTokenOptions } from '../../services/access-token.service';

function create(options: Partial<AccessTokenOptions> = {}) {
  const ref = jasmine.createSpyObj('MatDialogRef', ['close']);
  const full: AccessTokenOptions = {
    maxLifetimeDays: 365, defaultLifetimeDays: 30, maxPerUser: 20, unlimitedLifetimeAllowed: true, persistent: true, available: true,
    allowedScopes: [{ value: 'manage:read', description: 'r' }, { value: 'manage:write', description: 'w' }],
    ...options,
  };
  TestBed.configureTestingModule({
    imports: [CreateTokenDialogComponent, NoopAnimationsModule],
    providers: [{ provide: MatDialogRef, useValue: ref }, { provide: MAT_DIALOG_DATA, useValue: { options: full } }],
  });
  const fixture = TestBed.createComponent(CreateTokenDialogComponent);
  fixture.detectChanges();
  return { fixture, ref, cmp: fixture.componentInstance };
}

describe('CreateTokenDialogComponent', () => {
  it('defaults to the configured lifetime and offers presets up to the maximum', () => {
    const { cmp } = create();
    expect(cmp.days).toBe(30);
    expect(cmp.presets).toEqual([7, 30, 60, 90, 180, 365]);
  });

  it('caps presets at the server maximum', () => {
    const { cmp } = create({ maxLifetimeDays: 90, defaultLifetimeDays: 30 });
    expect(cmp.presets).toEqual([7, 30, 60, 90]);
  });

  it('rejects a too short name and does not close', () => {
    const { cmp, ref } = create();
    cmp.name = 'ab';
    cmp.submit();
    expect(cmp.error).toContain('3 to 60');
    expect(ref.close).not.toHaveBeenCalled();
  });

  it('submits trimmed name, selected scope and lifetime', () => {
    const { cmp, ref } = create();
    cmp.name = '  CI pipeline ';
    cmp.days = 90;
    cmp.toggle('manage:write', true);
    cmp.submit();
    expect(ref.close).toHaveBeenCalledWith({ name: 'CI pipeline', scopes: ['manage:write'], expiresInDays: 90 });
  });

  it('keeps a single management scope selected', () => {
    const { cmp } = create();
    cmp.toggle('manage:read', true);
    cmp.toggle('manage:write', true);
    expect([...cmp.selected]).toEqual(['manage:write']);
    cmp.toggle('manage:write', false);
    expect(cmp.selected.size).toBe(0);
  });

  it('shows an explanation and no scope rows for users without the management role', () => {
    const { fixture, cmp } = create({ allowedScopes: [] });
    expect(cmp.choices.length).toBe(0);
    expect((fixture.nativeElement as HTMLElement).textContent).toContain('no management role');
  });

  it('enables "Never until revoked" when the server allows it', () => {
    const { fixture } = create({ unlimitedLifetimeAllowed: true });
    const el = fixture.nativeElement as HTMLElement;
    expect(el.textContent).toContain('Never until revoked');
    expect((el.querySelector('[data-testid="never-checkbox"]') as HTMLInputElement).disabled).toBeFalse();
    expect(el.querySelector('[data-testid="never-hint"]')).toBeNull();
  });

  it('disables "Never until revoked" with an explanation when the server forbids it', () => {
    const { fixture, cmp, ref } = create({ unlimitedLifetimeAllowed: false });
    const el = fixture.nativeElement as HTMLElement;
    expect((el.querySelector('[data-testid="never-checkbox"]') as HTMLInputElement).disabled).toBeTrue();
    expect(el.querySelector('[data-testid="never-hint"]')!.textContent).toContain('Not available');
    cmp.setUnlimited(true);
    cmp.name = 'CI pipeline';
    cmp.submit();
    expect(cmp.unlimited).toBeFalse();
    expect(ref.close).toHaveBeenCalledWith({ name: 'CI pipeline', scopes: [], expiresInDays: 30 });
  });

  it('selecting Never disables the days input and submits unlimited without expiresInDays', async () => {
    const { fixture, cmp, ref } = create();
    const el = fixture.nativeElement as HTMLElement;
    (el.querySelector('[data-testid="never-checkbox"]') as HTMLInputElement).click();
    fixture.detectChanges();
    await fixture.whenStable();
    expect((el.querySelector('[data-testid="days-input"]') as HTMLSelectElement).disabled).toBeTrue();
    cmp.name = 'CI pipeline';
    cmp.submit();
    const result = ref.close.calls.mostRecent().args[0];
    expect(result).toEqual({ name: 'CI pipeline', scopes: [], unlimited: true });
    expect('expiresInDays' in result).toBeFalse();
  });
});
