import { ComponentFixture, TestBed } from '@angular/core/testing';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { MatDialog } from '@angular/material/dialog';
import { of, throwError } from 'rxjs';
import { AccessTokensComponent } from './access-tokens.component';
import { TokenRevealDialogComponent } from './token-reveal-dialog.component';
import { CreateTokenDialogComponent } from './create-token-dialog.component';
import { RotateTokenDialogComponent } from './rotate-token-dialog.component';
import { AccessToken, AccessTokenOptions, AccessTokenService } from '../../services/access-token.service';

const OPTIONS: AccessTokenOptions = {
  maxLifetimeDays: 365, defaultLifetimeDays: 30, maxPerUser: 2, unlimitedLifetimeAllowed: true, persistent: true, available: true,
  allowedScopes: [{ value: 'manage:read', description: 'r' }, { value: 'manage:write', description: 'w' }],
};

function token(id: string, status: AccessToken['status'] = 'ACTIVE'): AccessToken {
  return {
    id, name: 'name-' + id, displayPrefix: 'orbpat_abcd', scopes: ['manage:read'],
    createdAt: '2026-01-01T00:00:00Z', expiresAt: '2026-02-01T00:00:00Z', lastUsedAt: null, rotatedAt: null, status,
  };
}

describe('AccessTokensComponent', () => {
  let fixture: ComponentFixture<AccessTokensComponent>;
  let service: jasmine.SpyObj<AccessTokenService>;
  let dialog: jasmine.SpyObj<MatDialog>;

  function setup(tokens: AccessToken[]): void {
    service.options.and.returnValue(of(OPTIONS));
    service.list.and.returnValue(of(tokens));
    fixture = TestBed.createComponent(AccessTokensComponent);
    fixture.detectChanges();
  }

  const el = () => fixture.nativeElement as HTMLElement;

  beforeEach(async () => {
    service = jasmine.createSpyObj('AccessTokenService', ['list', 'options', 'create', 'rotate', 'delete']);
    dialog = jasmine.createSpyObj('MatDialog', ['open']);
    await TestBed.configureTestingModule({
      imports: [AccessTokensComponent, NoopAnimationsModule],
      providers: [{ provide: AccessTokenService, useValue: service }],
    })
      // The component imports MatDialogModule itself, so override the dialog service on the component.
      .overrideComponent(AccessTokensComponent, { set: { providers: [{ provide: MatDialog, useValue: dialog }] } })
      .compileComponents();
  });

  it('shows an empty state without tokens', () => {
    setup([]);
    expect(el().querySelector('[data-testid="empty"]')).not.toBeNull();
    expect(el().querySelectorAll('[data-testid="token-row"]').length).toBe(0);
  });

  it('lists tokens with status badge and never shows a secret', () => {
    setup([token('1'), token('2', 'EXPIRED')]);
    const rows = el().querySelectorAll('[data-testid="token-row"]');
    expect(rows.length).toBe(2);
    expect(rows[0].textContent).toContain('name-1');
    expect(rows[0].textContent).toContain('orbpat_abcd…');
    expect(rows[1].textContent).toContain('Expired');
    expect(el().textContent).toContain('2 of 2 tokens used');
  });

  it('renders Lifetime header, the date for dated tokens and "Never until revoked" for null expiry', () => {
    setup([token('1'), { ...token('2'), expiresAt: null }]);
    const headers = Array.from(el().querySelectorAll('th')).map(h => h.textContent!.trim());
    expect(headers).toContain('Lifetime');
    expect(headers).not.toContain('Expires');
    expect(headers).toContain('Created');
    const rows = el().querySelectorAll('[data-testid="token-row"]');
    expect(rows[0].textContent).toContain('Feb 1, 2026');
    expect(rows[0].textContent).not.toContain('Never until revoked');
    expect(rows[1].textContent).toContain('Never until revoked');
    expect(rows[1].textContent).toContain('Active');
  });

  it('shows the AI agents subtitle', () => {
    setup([]);
    expect(el().querySelector('.subtitle')!.textContent)
      .toContain('for scripts and AI agents, as an alternative to logging in');
  });

  it('disables generate when the per-user limit is reached', () => {
    setup([token('1'), token('2')]);
    const btn = el().querySelector('[data-testid="create-token"]') as HTMLButtonElement;
    expect(btn.disabled).toBeTrue();
  });

  it('create: opens the form, calls the API, then reveals the one-time value', () => {
    setup([]);
    service.create.and.returnValue(of({ token: token('9'), value: 'orbpat_SECRET' }));
    dialog.open.and.callFake(((cmp: unknown) => ({
      afterClosed: () => of(cmp === CreateTokenDialogComponent
        ? { name: 'ci job', scopes: ['manage:read'], expiresInDays: 30 }
        : true),
    })) as never);

    fixture.componentInstance.create();

    expect(service.create).toHaveBeenCalledWith({ name: 'ci job', scopes: ['manage:read'], expiresInDays: 30 });
    const reveal = dialog.open.calls.allArgs().find(a => a[0] === TokenRevealDialogComponent)!;
    expect((reveal[1] as { data: { name: string; value: string; rotated: boolean } }).data).toEqual(
      { name: 'name-9', value: 'orbpat_SECRET', rotated: false });
    expect((reveal[1] as { disableClose: boolean }).disableClose).toBeTrue();
  });

  it('create: cancelling the form creates nothing', () => {
    setup([]);
    dialog.open.and.returnValue({ afterClosed: () => of(null) } as never);

    fixture.componentInstance.create();

    expect(service.create).not.toHaveBeenCalled();
  });

  it('rotate: default Keep current lifetime sends an empty payload, then reveals the new value', () => {
    setup([token('1')]);
    service.rotate.and.returnValue(of({ token: token('1'), value: 'orbpat_NEW' }));
    dialog.open.and.callFake(((cmp: unknown) => ({
      afterClosed: () => of(cmp === RotateTokenDialogComponent ? {} : true),
    })) as never);

    fixture.componentInstance.rotate(token('1'));

    expect(service.rotate).toHaveBeenCalledWith('1', {});
    const reveal = dialog.open.calls.allArgs().find(a => a[0] === TokenRevealDialogComponent)!;
    expect((reveal[1] as { data: { rotated: boolean } }).data.rotated).toBeTrue();
  });

  it('rotate: an override payload is passed through unchanged', () => {
    setup([token('1')]);
    service.rotate.and.returnValue(of({ token: token('1'), value: 'orbpat_NEW' }));
    dialog.open.and.callFake(((cmp: unknown) => ({
      afterClosed: () => of(cmp === RotateTokenDialogComponent ? { unlimited: true } : true),
    })) as never);

    fixture.componentInstance.rotate(token('1'));

    expect(service.rotate).toHaveBeenCalledWith('1', { unlimited: true });
  });

  it('rotate and delete do nothing when not confirmed', () => {
    setup([token('1')]);
    dialog.open.and.returnValue({ afterClosed: () => of(null) } as never);

    fixture.componentInstance.rotate(token('1'));
    fixture.componentInstance.remove(token('1'));

    expect(service.rotate).not.toHaveBeenCalled();
    expect(service.delete).not.toHaveBeenCalled();
  });

  it('delete: removes the row after confirmation', () => {
    setup([token('1'), token('2')]);
    service.delete.and.returnValue(of(undefined));
    dialog.open.and.returnValue({ afterClosed: () => of(true) } as never);

    fixture.componentInstance.remove(token('1'));
    fixture.detectChanges();

    expect(service.delete).toHaveBeenCalledWith('1');
    expect(el().querySelectorAll('[data-testid="token-row"]').length).toBe(1);
  });

  it('shows a banner, no list call and a disabled Generate button while the database is down', () => {
    service.options.and.returnValue(of({ ...OPTIONS, available: false }));
    fixture = TestBed.createComponent(AccessTokensComponent);
    fixture.detectChanges();

    expect(el().querySelector('[data-testid="unavailable"]')!.textContent).toContain('unavailable');
    expect(service.list).not.toHaveBeenCalled();
    expect((el().querySelector('[data-testid="create-token"]') as HTMLButtonElement).disabled).toBeTrue();
    expect(el().querySelector('[data-testid="empty"]')).toBeNull();
  });

  it('warns that tokens are lost on restart when the store is not persistent', () => {
    service.options.and.returnValue(of({ ...OPTIONS, persistent: false }));
    service.list.and.returnValue(of([]));
    fixture = TestBed.createComponent(AccessTokensComponent);
    fixture.detectChanges();

    expect(el().textContent).toContain('lost when it restarts');
    expect(el().querySelector('[data-testid="unavailable"]')).toBeNull();
  });

  it('shows the backend error message when loading fails', () => {
    service.options.and.returnValue(throwError(() => ({ error: { message: 'Access token store is unavailable' } })));
    fixture = TestBed.createComponent(AccessTokensComponent);
    fixture.detectChanges();

    expect(el().querySelector('[data-testid="error"]')!.textContent).toContain('store is unavailable');
  });
});
