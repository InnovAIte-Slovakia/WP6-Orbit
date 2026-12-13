import { TestBed } from '@angular/core/testing';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { MatDialogRef, MAT_DIALOG_DATA } from '@angular/material/dialog';
import { TokenRevealDialogComponent } from './token-reveal-dialog.component';

describe('TokenRevealDialogComponent', () => {
  function create(rotated = false) {
    const ref = { disableClose: false, close: jasmine.createSpy('close') };
    TestBed.configureTestingModule({
      imports: [TokenRevealDialogComponent, NoopAnimationsModule],
      providers: [
        { provide: MatDialogRef, useValue: ref },
        { provide: MAT_DIALOG_DATA, useValue: { name: 'ci job', value: 'orbpat_TESTVALUE', rotated } },
      ],
    });
    const fixture = TestBed.createComponent(TokenRevealDialogComponent);
    fixture.detectChanges();
    return { fixture, ref, el: fixture.nativeElement as HTMLElement };
  }

  it('shows the token once, with a warning, and cannot be dismissed accidentally', () => {
    const { ref, el } = create();
    expect(el.querySelector('[data-testid="token-value"]')!.textContent).toContain('orbpat_TESTVALUE');
    expect(el.textContent).toContain('not be shown again');
    expect(ref.disableClose).toBeTrue();
  });

  it('builds a curl example that uses the token as a bearer', () => {
    const { fixture } = create();
    expect(fixture.componentInstance.curl).toContain('Authorization: Bearer orbpat_TESTVALUE');
  });

  it('mentions the old value is invalid after a rotation', () => {
    expect(create(true).el.textContent).toContain('previous value no longer works');
    TestBed.resetTestingModule();
    expect(create(false).el.textContent).not.toContain('previous value no longer works');
  });

  it('copies the token to the clipboard and confirms', async () => {
    const write = jasmine.createSpy('writeText').and.resolveTo();
    spyOnProperty(navigator, 'clipboard', 'get').and.returnValue({ writeText: write } as unknown as Clipboard);
    const { fixture } = create();

    await fixture.componentInstance.copy('orbpat_TESTVALUE', 'token');

    expect(write).toHaveBeenCalledWith('orbpat_TESTVALUE');
    expect(fixture.componentInstance.copied).toBe('token');
  });

  it('does not claim success when the clipboard is unavailable', async () => {
    spyOnProperty(navigator, 'clipboard', 'get').and.returnValue({
      writeText: () => Promise.reject(new Error('denied')),
    } as unknown as Clipboard);
    const { fixture } = create();

    await fixture.componentInstance.copy('x', 'token');

    expect(fixture.componentInstance.copied).toBeNull();
  });
});
