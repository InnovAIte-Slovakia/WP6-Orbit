import {
  Component,
  ElementRef,
  EventEmitter,
  Input,
  OnChanges,
  OnDestroy,
  OnInit,
  Output,
  SimpleChanges,
  ViewChild,
  ViewEncapsulation,
  ChangeDetectionStrategy,
  NgZone,
} from '@angular/core';


declare const require: any;

/**
 * A lightweight Monaco Editor wrapper component for Angular 17.
 * Loads Monaco from the assets/monaco/vs path (configured in angular.json).
 * Supports JavaScript and JSON language modes with dark theme.
 */
@Component({
  selector: 'app-monaco-editor',
  standalone: true,
  imports: [],
  changeDetection: ChangeDetectionStrategy.OnPush,
  encapsulation: ViewEncapsulation.None,
  template: `
    <div class="monaco-editor-host" #editorContainer></div>
  `,
  styles: [`
    .monaco-editor-host {
      width: 100%;
      height: 100%;
      min-height: 300px;
      border: 1px solid var(--space-border, #2a3550);
      border-radius: 6px;
      overflow: hidden;
    }
  `],
})
export class MonacoEditorComponent implements OnInit, OnChanges, OnDestroy {
  @ViewChild('editorContainer', { static: true }) editorContainer!: ElementRef<HTMLDivElement>;

  /** Language mode: 'javascript' | 'json' | 'text' */
  @Input() language: string = 'javascript';

  /** Current value of the editor */
  @Input() value: string = '';

  /** Whether the editor is read-only */
  @Input() readOnly: boolean = false;

  /** Height of the editor in pixels */
  @Input() height: number = 400;

  /** Emitted when the editor content changes */
  @Output() valueChange = new EventEmitter<string>();

  private editor: any = null;
  private monacoLoaded = false;
  private pendingValue: string | null = null;
  private resizeObserver: ResizeObserver | null = null;

  constructor(private readonly zone: NgZone) {}

  ngOnInit(): void {
    this.loadMonaco();
  }

  ngOnChanges(changes: SimpleChanges): void {
    if (changes['value'] && this.editor) {
      const newVal = changes['value'].currentValue ?? '';
      const currentVal = this.editor.getValue();
      if (newVal !== currentVal) {
        this.editor.setValue(newVal);
      }
    }
    if (changes['height'] && this.editor) {
      this.editorContainer.nativeElement.style.height = `${this.height}px`;
      this.editor.layout();
    }
    if (changes['readOnly'] && this.editor) {
      this.editor.updateOptions({ readOnly: this.readOnly });
    }
    if (changes['value'] && !this.editor) {
      this.pendingValue = changes['value'].currentValue ?? '';
    }
  }

  ngOnDestroy(): void {
    if (this.resizeObserver) {
      this.resizeObserver.disconnect();
      this.resizeObserver = null;
    }
    if (this.editor) {
      this.editor.dispose();
      this.editor = null;
    }
  }

  /** Force the editor to re-layout (call after container resize) */
  layout(): void {
    if (this.editor) {
      this.editor.layout();
    }
  }

  private loadMonaco(): void {
    const win = window as any;

    if (win.monaco) {
      this.initEditor(win.monaco);
      return;
    }

    // Set up AMD loader path for Monaco
    if (!win.require) {
      const loaderScript = document.createElement('script');
      loaderScript.src = 'assets/monaco/vs/loader.js';
      loaderScript.onload = () => this.configureAndLoad();
      document.head.appendChild(loaderScript);
    } else {
      this.configureAndLoad();
    }
  }

  private configureAndLoad(): void {
    const win = window as any;
    win.require.config({ paths: { vs: 'assets/monaco/vs' } });
    win.require(['vs/editor/editor.main'], (monaco: any) => {
      this.zone.run(() => this.initEditor(monaco));
    });
  }

  private initEditor(monaco: any): void {
    const container = this.editorContainer.nativeElement;
    container.style.height = `${this.height}px`;

    this.editor = monaco.editor.create(container, {
      value: this.pendingValue ?? this.value ?? '',
      language: this.language,
      theme: 'vs-dark',
      automaticLayout: false,
      minimap: { enabled: false },
      fontSize: 13,
      fontFamily: "'JetBrains Mono', 'Fira Code', 'Cascadia Code', Consolas, monospace",
      lineNumbers: 'on',
      scrollBeyondLastLine: false,
      wordWrap: 'off',
      readOnly: this.readOnly,
      tabSize: 2,
      insertSpaces: true,
      renderLineHighlight: 'all',
      scrollbar: {
        vertical: 'auto',
        horizontal: 'auto',
      },
      suggest: {
        showKeywords: true,
        showSnippets: true,
      },
    });

    this.editor.onDidChangeModelContent(() => {
      const val = this.editor.getValue();
      this.zone.run(() => this.valueChange.emit(val));
    });

    // Use ResizeObserver instead of automaticLayout to avoid infinite
    // expansion feedback loop when inside a mat-tab with overflow:visible
    this.resizeObserver = new ResizeObserver(() => {
      if (this.editor) {
        this.editor.layout();
      }
    });
    this.resizeObserver.observe(container);

    this.monacoLoaded = true;
    this.pendingValue = null;
  }
}
