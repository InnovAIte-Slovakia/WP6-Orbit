import { Injectable, NgZone } from '@angular/core';
import { BehaviorSubject, Observable } from 'rxjs';
import { AuthFetchService, LLM_PERMISSION_MESSAGE } from './auth-fetch.service';

// ── Public types ──────────────────────────────────────────────────────────────

export type LlmTaskStatus = 'pending' | 'running' | 'done' | 'error' | 'cancelled';

export interface LlmTask {
  /** Unique task ID (UUID-like) */
  id: string;
  /** Human-readable title shown in the LLM Requests screen */
  title: string;
  /** Short description of the context (e.g. "Hit Parade – global summary") */
  context: string;
  /** The prompt sent to the LLM */
  prompt: string;
  /** Current status */
  status: LlmTaskStatus;
  /** Status message while running */
  statusMsg: string;
  /** Final LLM response text */
  result: string;
  /** Error message if status === 'error' */
  error: string;
  /** When the task was created */
  createdAt: number;
  /** When the task finished (done or error) */
  finishedAt: number | null;
  /** True if the user has not yet visited the AI Tasks screen since this task completed */
  unread: boolean;
}

/**
 * Global singleton service that manages parallel LLM analysis requests.
 *
 * Any screen can call `submit()` to fire a request and immediately navigate
 * away. The request continues in the background. Users can visit the
 * /llm-requests screen at any time to see pending and completed results.
 *
 * Zone-aware: all BehaviorSubject updates run inside NgZone so OnPush
 * components re-render correctly even when fetch callbacks fire outside zone.
 */
@Injectable({ providedIn: 'root' })
export class LlmTaskService {

  private readonly tasksSubject = new BehaviorSubject<LlmTask[]>([]);
  private readonly controllers = new Map<string, AbortController>();

  constructor(
    private readonly zone: NgZone,
    private readonly authFetch: AuthFetchService,
  ) {}

  // ── Public observables ────────────────────────────────────────────────────

  /** Observable list of all tasks (newest first). */
  get tasks$(): Observable<LlmTask[]> {
    return this.tasksSubject.asObservable();
  }

  /** Snapshot of all tasks. */
  get tasks(): LlmTask[] {
    return this.tasksSubject.getValue();
  }

  /** Number of tasks currently pending or running. */
  get pendingCount(): number {
    return this.tasks.filter(t => t.status === 'pending' || t.status === 'running').length;
  }

  /** Number of completed (done, error, or cancelled) tasks not yet seen by the user. */
  get unreadCount(): number {
    return this.tasks.filter(t => (t.status === 'done' || t.status === 'error' || t.status === 'cancelled') && t.unread).length;
  }

  /** Observable that emits the pending count whenever tasks change. */
  get pendingCount$(): Observable<number> {
    return new Observable(observer => {
      return this.tasks$.subscribe(tasks => {
        observer.next(tasks.filter(t => t.status === 'pending' || t.status === 'running').length);
      });
    });
  }

  /** Observable that emits the unread completed count whenever tasks change. */
  get unreadCount$(): Observable<number> {
    return new Observable(observer => {
      return this.tasks$.subscribe(tasks => {
        observer.next(tasks.filter(t => (t.status === 'done' || t.status === 'error' || t.status === 'cancelled') && t.unread).length);
      });
    });
  }

  // ── Public actions ────────────────────────────────────────────────────────

  /**
   * Submit a new LLM analysis task.
   * The request is fired immediately in the background.
   * Returns the task ID so callers can optionally track it.
   */
  submit(title: string, context: string, prompt: string): string {
    const id = this.generateId();
    const task: LlmTask = {
      id,
      title,
      context,
      prompt,
      status: 'pending',
      statusMsg: 'Queued…',
      result: '',
      error: '',
      createdAt: Date.now(),
      finishedAt: null,
      unread: false,
    };

    this.addTask(task);
    this.executeTask(id);
    return id;
  }

  /** Mark all completed tasks as read (call when user visits AI Tasks screen). */
  markAllRead(): void {
    this.zone.run(() => {
      const current = this.tasksSubject.getValue();
      this.tasksSubject.next(
        current.map(t => ({ ...t, unread: false }))
      );
    });
  }

  /**
   * Cancel a pending or running task.
   * Aborts the in-flight fetch (closes the SSE connection on the frontend side)
   * and immediately transitions the task to the 'cancelled' state.
   */
  cancel(id: string): void {
    this.controllers.get(id)?.abort();
    this.updateTask(id, { status: 'cancelled', statusMsg: '', finishedAt: Date.now() });
  }

  /** Remove a completed/errored/cancelled task from the list. */
  dismiss(id: string): void {
    const current = this.tasksSubject.getValue();
    this.tasksSubject.next(current.filter(t => t.id !== id));
  }

  /** Remove all completed/errored/cancelled tasks. */
  dismissAll(): void {
    const current = this.tasksSubject.getValue();
    this.tasksSubject.next(current.filter(t => t.status === 'pending' || t.status === 'running'));
  }

  // ── Private ───────────────────────────────────────────────────────────────

  private addTask(task: LlmTask): void {
    const current = this.tasksSubject.getValue();
    // Newest first
    this.tasksSubject.next([task, ...current]);
  }

  private updateTask(id: string, patch: Partial<LlmTask>): void {
    // Always run inside Angular zone so OnPush components re-render
    this.zone.run(() => {
      const current = this.tasksSubject.getValue();
      this.tasksSubject.next(
        current.map(t => t.id === id ? { ...t, ...patch } : t)
      );
    });
  }

  private executeTask(id: string): void {
    const task = this.tasksSubject.getValue().find(t => t.id === id);
    if (!task) return;

    this.updateTask(id, { status: 'running', statusMsg: 'Sending to LLM…' });

    const controller = new AbortController();
    this.controllers.set(id, controller);

    this.authFetch.withAuth({ 'Content-Type': 'application/json', 'Accept': 'text/event-stream' })
    .then(headers => fetch('/api/llm/prompt', {
      method: 'POST',
      headers,
      body: JSON.stringify({ prompt: task.prompt }),
      signal: controller.signal,
    })).then(response => {
      if (!response.ok) {
        if (this.authFetch.isLoginRequired(response.status)) {
          // Lazy login: drop the pending task (no orphan error card) and redirect silently.
          this.dismiss(id);
          this.authFetch.login();
          return;
        }
        this.updateTask(id, {
          status: 'error',
          error: response.status === 403 ? LLM_PERMISSION_MESSAGE : `HTTP error ${response.status}`,
          statusMsg: '',
          finishedAt: Date.now(),
          unread: true,
        });
        this.notifyCompletion(task.title, false);
        return;
      }

      const reader = response.body!.getReader();
      const decoder = new TextDecoder();
      let buffer = '';
      const resultRef = { value: '' };

      const processChunk = ({ done, value }: ReadableStreamReadResult<Uint8Array>): Promise<void> => {
        if (done) {
          this.handleStreamDone(id, task.title, resultRef.value);
          return Promise.resolve();
        }

        buffer += decoder.decode(value, { stream: true });
        const lines = buffer.split('\n');
        buffer = lines.pop() || '';

        this.parseSseLines(lines, id, task.title, resultRef);

        return reader.read().then(processChunk);
      };

      reader.read().then(processChunk).catch(err => {
        if (err?.name === 'AbortError') return; // cancelled – no further action
        this.updateTask(id, {
          status: 'error',
          error: 'Stream error: ' + (err?.message ?? String(err)),
          statusMsg: '',
          finishedAt: Date.now(),
          unread: true,
        });
        this.notifyCompletion(task.title, false);
      });

    }).catch(err => {
      if (err?.name === 'AbortError') return; // cancelled – no further action
      this.updateTask(id, {
        status: 'error',
        error: 'Connection error: ' + (err?.message ?? String(err)),
        statusMsg: '',
        finishedAt: Date.now(),
        unread: true,
      });
      this.notifyCompletion(task.title, false);
    }).finally(() => {
      this.controllers.delete(id);
    });
  }

  /**
   * Show a browser notification when a task completes.
   * Silently skips if the Notification API is unavailable or permission denied.
   */
  private notifyCompletion(title: string, success: boolean): void {
    if (typeof Notification === 'undefined') return;
    if (Notification.permission === 'denied') return;

    const show = () => {
      try {
        new Notification(success ? '✅ LLM Analysis Ready' : '❌ LLM Analysis Failed', {
          body: title,
          icon: '/favicon.ico',
          tag: 'orbit-llm-task',
        });
      } catch {
        // Ignore – notifications not supported in this context
      }
    };

    if (Notification.permission === 'granted') {
      show();
    } else {
      Notification.requestPermission().then(perm => {
        if (perm === 'granted') show();
      }).catch(() => {});
    }
  }

  private handleStreamDone(id: string, taskTitle: string, result: string): void {
    if (!result) {
      this.updateTask(id, {
        status: 'error',
        error: 'No response received from the model.',
        statusMsg: '',
        finishedAt: Date.now(),
        unread: true,
      });
      this.notifyCompletion(taskTitle, false);
    } else {
      this.updateTask(id, {
        status: 'done',
        result,
        statusMsg: '',
        finishedAt: Date.now(),
        unread: true,
      });
      this.notifyCompletion(taskTitle, true);
    }
  }

  private dispatchSseEvent(
    eventName: string,
    eventData: string,
    id: string,
    taskTitle: string,
    resultRef: { value: string },
  ): void {
    try {
      const parsed = JSON.parse(eventData);
      const msg = parsed.message || eventData;

      if (eventName === 'status') {
        this.updateTask(id, { statusMsg: msg });
      } else if (eventName === 'response') {
        resultRef.value = msg;
        this.updateTask(id, { result: msg });
      } else if (eventName === 'error') {
        this.updateTask(id, {
          status: 'error',
          error: msg,
          statusMsg: '',
          finishedAt: Date.now(),
          unread: true,
        });
        this.notifyCompletion(taskTitle, false);
      }
    } catch {
      if (eventName === 'response') {
        resultRef.value = eventData;
        this.updateTask(id, { result: eventData });
      }
    }
  }

  private parseSseLines(
    lines: string[],
    id: string,
    taskTitle: string,
    resultRef: { value: string },
  ): void {
    let eventName = '';
    let eventData = '';

    for (const line of lines) {
      if (line.startsWith('event:')) {
        eventName = line.substring(6).trim();
      } else if (line.startsWith('data:')) {
        eventData = line.substring(5).trim();
      } else if (line === '' && eventName && eventData) {
        this.dispatchSseEvent(eventName, eventData, id, taskTitle, resultRef);
        eventName = '';
        eventData = '';
      }
    }
  }

  private generateId(): string {
    return crypto.randomUUID();
  }
}
