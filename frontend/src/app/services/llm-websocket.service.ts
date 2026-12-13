import { Injectable } from '@angular/core';
import { Subject, Observable, BehaviorSubject } from 'rxjs';
import { HttpClient } from '@angular/common/http';
import { AuthFetchService, LLM_PERMISSION_MESSAGE } from './auth-fetch.service';

export type LlmMessageType = 'status' | 'response' | 'error';

export interface LlmMessage {
  type: LlmMessageType;
  message: string;
}

export interface LlmModelInfo {
  name: string;
  status: 'PENDING' | 'UP' | 'DOWN';
}

/**
 * Service for communicating with the backend LLM via Server-Sent Events (SSE).
 * Tracks the active model and exposes helpers to switch it.
 */
@Injectable({
  providedIn: 'root'
})
export class LlmWebSocketService {

  private readonly messageSubject = new Subject<LlmMessage>();
  private readonly connectionSubject = new Subject<boolean>();
  private _isConnected = false;
  private currentEventSource: EventSource | null = null;

  /** Currently active model name (mirrors backend state). */
  private readonly activeModelSubject = new BehaviorSubject<string>('');

  constructor(
    private readonly http: HttpClient,
    private readonly authFetch: AuthFetchService,
  ) {}

  // ── Connection lifecycle ──────────────────────────────────────────────────

  connect(wsUrl?: string): void {
    this._isConnected = true;
    this.connectionSubject.next(true);
  }

  disconnect(): void {
    if (this.currentEventSource) {
      this.currentEventSource.close();
      this.currentEventSource = null;
    }
    this._isConnected = false;
    this.connectionSubject.next(false);
  }

  // ── Model management ──────────────────────────────────────────────────────

  /** Observable of the currently active model name. */
  get activeModel$(): Observable<string> {
    return this.activeModelSubject.asObservable();
  }

  /** Current active model name (snapshot). */
  get activeModel(): string {
    return this.activeModelSubject.getValue();
  }

  /** Update the local active model cache (called after a successful backend switch). */
  setActiveModelLocal(model: string): void {
    this.activeModelSubject.next(model);
  }

  /**
   * Tell the backend to switch the active model.
   * Returns an Observable that emits the new active model name on success.
   */
  switchActiveModel(model: string): Observable<{ activeModel: string; primaryModel: string; autoSwitched: boolean; message: string }> {
    return this.http.post<{ activeModel: string; primaryModel: string; autoSwitched: boolean; message: string }>(
      '/api/llm/active-model',
      { model }
    );
  }

  /**
   * Tell the backend to set the primary model (for adaptive failover).
   * If the new primary is UP it also becomes the active model immediately.
   * Returns an Observable that emits the updated state on success.
   */
  switchPrimaryModel(model: string): Observable<{ activeModel: string; primaryModel: string; autoSwitched: boolean; message: string }> {
    return this.http.post<{ activeModel: string; primaryModel: string; autoSwitched: boolean; message: string }>(
      '/api/llm/primary-model',
      { model }
    );
  }

  // ── Prompt sending ────────────────────────────────────────────────────────

  /**
   * Send a prompt to the LLM via SSE streaming.
   * @param prompt  The user prompt.
   * @param model   Optional model override; if omitted the backend uses its active model.
   */
  sendPrompt(prompt: string, model?: string): void {
    if (!this._isConnected) {
      this.messageSubject.next({
        type: 'error',
        message: 'Not connected to server.'
      });
      return;
    }

    if (this.currentEventSource) {
      this.currentEventSource.close();
      this.currentEventSource = null;
    }

    this.sendPromptViaFetch(prompt, model);
  }

  private sendPromptViaFetch(prompt: string, model?: string): void {
    const body: Record<string, string> = { prompt };
    if (model) {
      body['model'] = model;
    }

    this.authFetch.withAuth({
      'Content-Type': 'application/json',
      'Accept': 'text/event-stream'
    }).then(headers => fetch('/api/llm/prompt', {
      method: 'POST',
      headers,
      body: JSON.stringify(body)
    })).then(response => {
      if (!response.ok) {
        if (this.authFetch.isLoginRequired(response.status)) {
          // Silent lazy login: redirect, no error bubble before it.
          this.authFetch.login();
          return;
        }
        if (response.status === 403) {
          this.messageSubject.next({ type: 'error', message: LLM_PERMISSION_MESSAGE });
          return;
        }
        this.messageSubject.next({
          type: 'error',
          message: `HTTP error: ${response.status}`
        });
        return;
      }

      const reader = response.body!.getReader();
      const decoder = new TextDecoder();
      let buffer = '';

      const processChunk = ({ done, value }: ReadableStreamReadResult<Uint8Array>): Promise<void> => {
        if (done) {
          return Promise.resolve();
        }

        buffer += decoder.decode(value, { stream: true });
        const lines = buffer.split('\n');
        buffer = lines.pop() || '';

        let eventName = '';
        let eventData = '';

        for (const line of lines) {
          if (line.startsWith('event:')) {
            eventName = line.substring(6).trim();
          } else if (line.startsWith('data:')) {
            eventData = line.substring(5).trim();
          } else if (line === '' && eventName && eventData) {
            try {
              const parsed = JSON.parse(eventData);
              this.messageSubject.next({
                type: eventName as LlmMessageType,
                message: parsed.message || eventData
              });
            } catch {
              this.messageSubject.next({
                type: eventName as LlmMessageType,
                message: eventData
              });
            }
            eventName = '';
            eventData = '';
          }
        }

        return reader.read().then(processChunk);
      };

      reader.read().then(processChunk).catch(err => {
        console.error('SSE stream error', err);
        this.messageSubject.next({
          type: 'error',
          message: 'Stream connection error: ' + err.message
        });
      });

    }).catch(err => {
      console.error('Fetch error', err);
      this.messageSubject.next({
        type: 'error',
        message: 'Connection error: ' + err.message
      });
    });
  }

  // ── Observables ───────────────────────────────────────────────────────────

  get messages$(): Observable<LlmMessage> {
    return this.messageSubject.asObservable();
  }

  get connected$(): Observable<boolean> {
    return this.connectionSubject.asObservable();
  }

  get isConnected(): boolean {
    return this._isConnected;
  }
}
