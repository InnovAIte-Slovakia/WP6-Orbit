import { Injectable, NgZone, OnDestroy } from '@angular/core';
import { Observable, BehaviorSubject } from 'rxjs';

export type MonitoringSource = 'PROMETHEUS' | 'LOKI' | 'TEMPO' | 'ORBIT_AGENT' | 'OPENSEARCH';
export type MonitoringLevel = 'INFO' | 'WARNING' | 'ERROR' | 'DEBUG' | 'TRACE' | 'UNKNOWN';

export interface MonitoringEntry {
  source: MonitoringSource;
  timestamp: string;
  epochMillis: number;
  message: string;
  level: MonitoringLevel;
  labels?: Record<string, string>;
  value?: number;
  metricName?: string;
  traceId?: string;
  rootSpanName?: string;
  durationMs?: number;
  structured?: Record<string, unknown>;
}

/**
 * Service that connects to the backend SSE endpoints for Prometheus, Loki, and Tempo
 * and exposes Observables of MonitoringEntry objects.
 *
 * Design goals:
 * - Latest entries appear at the top (newest-first).
 * - Ring-buffer: never keeps more than MAX_ENTRIES per source in memory.
 */
@Injectable({ providedIn: 'root' })
export class MonitoringService implements OnDestroy {

  /** Maximum entries kept in memory per source. */
  static readonly MAX_ENTRIES = 200;

  private readonly eventSources: Map<MonitoringSource, EventSource> = new Map();
  private readonly subjects: Map<MonitoringSource, BehaviorSubject<MonitoringEntry[]>> = new Map();
  private readonly connectedSubjects: Map<MonitoringSource, BehaviorSubject<boolean>> = new Map();
  private readonly buffers: Map<MonitoringSource, MonitoringEntry[]> = new Map();
  constructor(private readonly zone: NgZone) {}

  ngOnDestroy(): void {
    this.disconnectAll();
  }

  // ── Public API ────────────────────────────────────────────────────────────

  /** Returns an Observable that emits the current ring-buffer for the given source.
   *  Uses BehaviorSubject so late subscribers immediately receive the current buffer. */
  stream(source: MonitoringSource): Observable<MonitoringEntry[]> {
    if (!this.subjects.has(source)) {
      this.subjects.set(source, new BehaviorSubject<MonitoringEntry[]>([]));
      this.buffers.set(source, []);
    }
    return this.subjects.get(source)!.asObservable();
  }

  /** Returns an Observable that emits true once the SSE connection is established (heartbeat received). */
  connected$(source: MonitoringSource): Observable<boolean> {
    if (!this.connectedSubjects.has(source)) {
      this.connectedSubjects.set(source, new BehaviorSubject<boolean>(false));
    }
    return this.connectedSubjects.get(source)!.asObservable();
  }

  /** Connect to the backend SSE endpoint for the given source. */
  connect(source: MonitoringSource): void {
    if (this.eventSources.has(source)) return; // already connected

    // Ensure subjects exist
    if (!this.subjects.has(source)) {
      this.subjects.set(source, new BehaviorSubject<MonitoringEntry[]>([]));
      this.buffers.set(source, []);
    }
    if (!this.connectedSubjects.has(source)) {
      this.connectedSubjects.set(source, new BehaviorSubject<boolean>(false));
    }

    const path = this.sseUrl(source);
    const es = new EventSource(path);

    es.addEventListener('entry', (event: MessageEvent) => {
      this.zone.run(() => {
        try {
          const entry: MonitoringEntry = JSON.parse(event.data);
          this.pushEntry(source, entry);
          // Mark as connected when first entry arrives
          const connSubject = this.connectedSubjects.get(source);
          if (connSubject && !connSubject.getValue()) {
            connSubject.next(true);
          }
        } catch (e) {
          console.warn('[MonitoringService] Failed to parse entry', e);
        }
      });
    });

    es.addEventListener('heartbeat', () => {
      // Mark the source as connected on first heartbeat
      this.zone.run(() => {
        const connSubject = this.connectedSubjects.get(source);
        if (connSubject && !connSubject.getValue()) {
          connSubject.next(true);
        }
      });
    });

    es.onerror = () => {
      console.warn(`[MonitoringService] SSE error for ${source}, will reconnect…`);
      es.close();
      this.eventSources.delete(source);
      // Mark as disconnected
      this.zone.run(() => {
        this.connectedSubjects.get(source)?.next(false);
      });
      // Reconnect after 5 s
      setTimeout(() => this.connect(source), 5000);
    };

    this.eventSources.set(source, es);
  }

  /** Disconnect from the SSE endpoint for the given source. */
  disconnect(source: MonitoringSource): void {
    const es = this.eventSources.get(source);
    if (es) {
      es.close();
      this.eventSources.delete(source);
    }
  }

  /** Disconnect all sources. */
  disconnectAll(): void {
    this.eventSources.forEach(es => es.close());
    this.eventSources.clear();
  }

  /** Clear the ring-buffer for a source. */
  clear(source: MonitoringSource): void {
    this.buffers.set(source, []);
    this.emit(source);
  }

  // ── Internals ─────────────────────────────────────────────────────────────

  private pushEntry(source: MonitoringSource, entry: MonitoringEntry): void {
    const buf = this.buffers.get(source) ?? [];
    // Append then re-sort DESC (newest first).
    // The backend sends entries newest-first per batch, but each individual SSE
    // event arrives sequentially, so we sort after every insert to guarantee order.
    buf.push(entry);
    buf.sort((a, b) => b.epochMillis - a.epochMillis);
    // Cap ring-buffer
    if (buf.length > MonitoringService.MAX_ENTRIES) {
      buf.splice(MonitoringService.MAX_ENTRIES);
    }
    this.buffers.set(source, buf);
    this.emit(source);
  }

  private emit(source: MonitoringSource): void {
    const subject = this.subjects.get(source);
    const buf = this.buffers.get(source) ?? [];
    subject?.next([...buf]);
  }

  private sseUrl(source: MonitoringSource): string {
    const base = '/api/monitoring';
    switch (source) {
      case 'PROMETHEUS':  return `${base}/prometheus/stream`;
      case 'LOKI':        return `${base}/loki/stream`;
      case 'TEMPO':       return `${base}/tempo/stream`;
      case 'ORBIT_AGENT': return `${base}/orbit-agent/stream`;
      case 'OPENSEARCH':  return `${base}/opensearch/stream`;
    }
  }
}
