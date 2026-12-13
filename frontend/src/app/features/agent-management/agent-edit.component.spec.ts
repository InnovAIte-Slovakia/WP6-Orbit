import { TestBed } from '@angular/core/testing';
import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ActivatedRoute, convertToParamMap, provideRouter } from '@angular/router';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { AgentEditComponent, FLOW_TYPE_SOURCES, FlowTypeName } from './agent-edit.component';

function create() {
  TestBed.configureTestingModule({
    imports: [AgentEditComponent, NoopAnimationsModule],
    providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([])],
  });
  const fixture = TestBed.createComponent(AgentEditComponent);
  fixture.detectChanges(); // ngOnInit -> buildForm (route has no :name, so the form keeps its defaults)
  TestBed.inject(HttpTestingController).match(() => true);
  return { fixture, cmp: fixture.componentInstance };
}

describe('AgentEditComponent flow type / source compatibility', () => {
  it('defaults to LLM + LOKI with only LOKI, PROMETHEUS, TEMPO, OPENSEARCH selectable', () => {
    const { cmp } = create();
    expect(cmp.form.get('flowType')?.value).toBe('LLM');
    expect(cmp.form.get('source')?.value).toBe('LOKI');
    expect(cmp.isSourceFixed).toBeFalse();
    expect(cmp.isSourceAllowed('LOKI')).toBeTrue();
    expect(cmp.isSourceAllowed('PROMETHEUS')).toBeTrue();
    expect(cmp.isSourceAllowed('TEMPO')).toBeTrue();
    expect(cmp.isSourceAllowed('OPENSEARCH')).toBeTrue();
    expect(cmp.isSourceAllowed('LLM_LOG')).toBeFalse();
  });

  it('REGEX allows only LOKI', () => {
    const { cmp } = create();
    cmp.setFlowType('REGEX');
    expect(cmp.form.get('source')?.value).toBe('LOKI');
    expect(cmp.isSourceAllowed('LOKI')).toBeTrue();
    expect(cmp.isSourceAllowed('PROMETHEUS')).toBeFalse();
    expect(cmp.isSourceAllowed('TEMPO')).toBeFalse();
    expect(cmp.isSourceAllowed('OPENSEARCH')).toBeFalse();
  });

  it('CONDITION switches the source to PROMETHEUS and sets a prometheus target', () => {
    const { cmp } = create();
    cmp.setFlowType('CONDITION');
    expect(cmp.form.get('source')?.value).toBe('PROMETHEUS');
    expect(cmp.form.get('prometheusTarget')?.value).toBeTruthy();
    expect(cmp.isSourceAllowed('LOKI')).toBeFalse();
  });

  it('REGEX from a PROMETHEUS flow falls back to LOKI', () => {
    const { cmp } = create();
    cmp.setSource('PROMETHEUS');
    cmp.setFlowType('REGEX');
    expect(cmp.form.get('source')?.value).toBe('LOKI');
  });

  for (const type of ['JUDGING', 'LLM_LOG_JS'] as const) {
    it(`${type} fixes the source to LLM_LOG`, () => {
      const { cmp } = create();
      cmp.setFlowType(type);
      expect(cmp.form.get('source')?.value).toBe('LLM_LOG');
      expect(cmp.isSourceFixed).toBeTrue();
    });
  }

  it('leaving JUDGING for LLM restores a selectable source instead of leaving LLM_LOG selected', () => {
    const { cmp } = create();
    cmp.setFlowType('JUDGING');
    cmp.setFlowType('LLM');
    expect(cmp.form.get('source')?.value).toBe('LOKI');
    expect(cmp.isSourceFixed).toBeFalse();
  });

  it('keeps the current source when it is still allowed for the new flow type', () => {
    const { cmp } = create();
    cmp.setSource('TEMPO');
    cmp.setFlowType('JS');
    expect(cmp.form.get('source')?.value).toBe('TEMPO');
  });

  it('ignores a source click that the current flow type does not allow', () => {
    const { cmp } = create();
    cmp.setFlowType('REGEX');
    cmp.setSource('TEMPO');
    expect(cmp.form.get('source')?.value).toBe('LOKI');
    expect(cmp.form.get('flowType')?.value).toBe('REGEX');
  });

  it('OPENSEARCH is selectable for LLM and JS, uses the log prompt, and REGEX falls back to LOKI', () => {
    const { cmp } = create();
    cmp.setSource('OPENSEARCH');
    expect(cmp.form.get('source')?.value).toBe('OPENSEARCH');
    expect(cmp.form.get('prompt')?.value).toBe(cmp.defaultLokiPrompt);
    expect(cmp.form.get('opensearchQuery')?.value).toBe('{"match_all":{}}');
    expect(cmp.form.get('opensearchIndex')?.value).toBe('');
    cmp.setFlowType('JS');
    expect(cmp.form.get('source')?.value).toBe('OPENSEARCH');
    cmp.setFlowType('REGEX');
    expect(cmp.form.get('source')?.value).toBe('LOKI');
    cmp.setFlowType('CONDITION');
    expect(cmp.form.get('source')?.value).toBe('PROMETHEUS');
  });

  it('pre-fills a new OPENSEARCH flow from query params', () => {
    TestBed.configureTestingModule({
      imports: [AgentEditComponent, NoopAnimationsModule],
      providers: [
        provideHttpClient(), provideHttpClientTesting(), provideRouter([]),
        {
          provide: ActivatedRoute,
          useValue: {
            snapshot: {
              paramMap: convertToParamMap({ name: 'new' }),
              queryParamMap: convertToParamMap({
                opensearchQuery: '{"term":{"level":"ERROR"}}',
                opensearchIndex: 'logs-*',
                source: 'OPENSEARCH',
              }),
            },
          },
        },
      ],
    });
    const fixture = TestBed.createComponent(AgentEditComponent);
    fixture.detectChanges();
    TestBed.inject(HttpTestingController).match(() => true);
    const cmp = fixture.componentInstance;
    expect(cmp.form.get('source')?.value).toBe('OPENSEARCH');
    expect(cmp.form.get('opensearchQuery')?.value).toBe('{"term":{"level":"ERROR"}}');
    expect(cmp.form.get('opensearchIndex')?.value).toBe('logs-*');
    expect(cmp.form.get('prompt')?.value).toBe(cmp.defaultLokiPrompt);
  });

  it('every flow type lists at least one source and its first entry is allowed', () => {
    const { cmp } = create();
    for (const type of Object.keys(FLOW_TYPE_SOURCES) as FlowTypeName[]) {
      expect(FLOW_TYPE_SOURCES[type].length).toBeGreaterThan(0);
      cmp.setFlowType(type);
      expect(cmp.isSourceAllowed(cmp.form.get('source')?.value)).toBeTrue();
    }
  });

  it('renders tabs in dependency order: Flow Type, Data Source, Schedule, Loki Reporting', async () => {
    const { fixture } = create();
    await fixture.whenStable();
    fixture.detectChanges();
    const labels = Array.from<HTMLElement>(fixture.nativeElement.querySelectorAll('.mat-mdc-tab'))
      .map(el => el.textContent?.replace(/\s+/g, ' ').trim());
    expect(labels).toEqual([
      jasmine.stringMatching(/Flow Type$/),
      jasmine.stringMatching(/Data Source$/),
      jasmine.stringMatching(/Schedule$/),
      jasmine.stringMatching(/Loki Reporting$/),
    ]);
  });
});
