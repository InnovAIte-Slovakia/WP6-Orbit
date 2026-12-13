import { Injectable } from '@angular/core';
import { DomSanitizer, SafeHtml } from '@angular/platform-browser';
import DOMPurify from 'dompurify';

/**
 * Shared YAML syntax-highlight service.
 *
 * Tokenizes YAML text into syntax-highlighted HTML using the same CSS token
 * classes (.yk-*) used by both AgentListComponent and AgentEditComponent.
 *
 * The overlay pattern:
 *   <pre class="yaml-highlight" [innerHTML]="svc.highlight(text)"></pre>
 *   <textarea class="yaml-textarea" [(ngModel)]="text" (ngModelChange)="onYamlChange()"></textarea>
 *
 * Token CSS classes emitted:
 *   .yk-comment, .yk-key, .yk-colon, .yk-string, .yk-value,
 *   .yk-bool, .yk-null, .yk-number, .yk-marker, .yk-scalar,
 *   .yk-scalar-indicator, .yk-anchor
 */
@Injectable({ providedIn: 'root' })
export class YamlHighlightService {

  constructor(private readonly sanitizer: DomSanitizer) {}

  /**
   * Convert a raw YAML string into a DomSanitizer-trusted SafeHtml value
   * ready to bind to [innerHTML] on the <pre> highlight layer.
   */
  highlight(yaml: string): SafeHtml {
    if (!yaml) return this.sanitizer.bypassSecurityTrustHtml(''); // NOSONAR
    const lines = yaml.split('\n');
    const html  = lines.map(line => this.highlightLine(line)).join('\n');
    const sanitized = DOMPurify.sanitize(html + '\n');
    return this.sanitizer.bypassSecurityTrustHtml(sanitized); // NOSONAR
  }

  // ── private tokenizer ─────────────────────────────────────────────────────

  private highlightLine(line: string): string {
    const commentMatch = /^(\s*)(#.*)$/.exec(line);
    if (commentMatch) {
      return this.esc(commentMatch[1]) +
             `<span class="yk-comment">${this.esc(commentMatch[2])}</span>`;
    }

    const listMatch = /^(\s*)(- )(.*)$/.exec(line);
    if (listMatch) {
      const indent = this.esc(listMatch[1]);
      const marker = `<span class="yk-marker">${this.esc(listMatch[2])}</span>`;
      const rest   = this.highlightKeyValue(listMatch[3]);
      return indent + marker + rest;
    }

    return this.highlightKeyValue(line);
  }

  private highlightKeyValue(text: string): string {
    const kvMatch = /^(\s*)([^:#\s][^:\s]*)(\s*:\s*)(.+)$/.exec(text); // NOSONAR
    if (kvMatch) {
      const indent = this.esc(kvMatch[1]);
      const key    = `<span class="yk-key">${this.esc(kvMatch[2])}</span>`;
      const colon  = `<span class="yk-colon">${this.esc(kvMatch[3])}</span>`;
      const value  = this.highlightValue(kvMatch[4]);
      return indent + key + colon + value;
    }

    const indentMatch = /^(\s+)(\S.*)$/.exec(text);
    if (indentMatch) {
      return this.esc(indentMatch[1]) +
             `<span class="yk-scalar">${this.esc(indentMatch[2])}</span>`;
    }

    return this.esc(text);
  }

  private highlightValue(value: string): string {
    if (!value) return '';

    if (/^\s*[|>][-+]?\s*$/.test(value)) {
      return `<span class="yk-scalar-indicator">${this.esc(value)}</span>`;
    }

    const commentIdx = value.lastIndexOf(' #');
    if (commentIdx !== -1) {
      const before  = value.slice(0, commentIdx);
      const comment = value.slice(commentIdx + 1);
      return this.highlightValue(before) +
             ` <span class="yk-comment">${this.esc(comment)}</span>`;
    }

    if (/^['"]/.test(value.trim())) {
      return `<span class="yk-string">${this.esc(value)}</span>`;
    }

    if (/^\s*(true|false|yes|no|on|off)\s*$/i.test(value)) {
      return `<span class="yk-bool">${this.esc(value)}</span>`;
    }

    if (/^\s*(null|~)\s*$/.test(value)) {
      return `<span class="yk-null">${this.esc(value)}</span>`;
    }

    if (/^\s*-?\d+(\.\d+)?\s*$/.test(value)) {
      return `<span class="yk-number">${this.esc(value)}</span>`;
    }

    if (/^\s*[&*]/.test(value)) {
      return `<span class="yk-anchor">${this.esc(value)}</span>`;
    }

    return `<span class="yk-value">${this.esc(value)}</span>`;
  }

  private esc(s: string): string {
    return s
      .replaceAll('&', '&amp;')
      .replaceAll('<', '&lt;')
      .replaceAll('>', '&gt;');
  }
}
