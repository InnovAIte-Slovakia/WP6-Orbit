import { Component, OnInit, OnDestroy, ViewChild, ElementRef, AfterViewChecked } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { MatIconModule } from '@angular/material/icon';
import { MatInputModule } from '@angular/material/input';
import { MatFormFieldModule } from '@angular/material/form-field';
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner';
import { MatTooltipModule } from '@angular/material/tooltip';
import { Subscription } from 'rxjs';
import { LlmWebSocketService, LlmMessage } from '../../services/llm-websocket.service';

interface ChatMessage {
  type: 'user' | 'assistant' | 'status' | 'error';
  content: string;
  timestamp: Date;
}

@Component({
  selector: 'app-chat',
  standalone: true,
  imports: [
    CommonModule,
    FormsModule,
    MatButtonModule,
    MatIconModule,
    MatInputModule,
    MatFormFieldModule,
    MatProgressSpinnerModule,
    MatTooltipModule,
  ],
  template: `
    <div class="page-container">
      <div class="chat-container">
        <!-- Connection status bar -->
        <div class="connection-bar" [class.connected]="isConnected" [class.disconnected]="!isConnected">
          <mat-icon style="font-size: 16px; height: 16px; width: 16px;">
            {{ isConnected ? 'wifi' : 'wifi_off' }}
          </mat-icon>
          <span>{{ isConnected ? 'Connected to ORBIT backend' : 'Connecting...' }}</span>
          @if (isConnected && activeModel) {
            <span class="model-chip" matTooltip="Active LLM model">
              <mat-icon style="font-size:12px;height:12px;width:12px;vertical-align:middle;">smart_toy</mat-icon>
              {{ activeModel }}
            </span>
          }
        </div>

        <!-- Messages area -->
        <div class="chat-messages" #messagesContainer>
          @if (messages.length === 0) {
            <div class="empty-chat">
              <mat-icon style="font-size: 48px; height: 48px; width: 48px; color: #4a5568; filter: drop-shadow(0 0 12px rgba(192, 132, 252, 0.3));">chat_bubble_outline</mat-icon>
              <p>Start a conversation with the LLM</p>
            </div>
          }

          @for (msg of messages; track $index) {
            <div class="message" [class]="'message-' + msg.type">
              <div class="message-bubble">{{ msg.content }}</div>
              <div class="message-time">{{ msg.timestamp | date:'HH:mm:ss' }}</div>
            </div>
          }

          @if (isProcessing) {
            <div class="message message-status">
              <div class="message-bubble" style="display: flex; align-items: center; gap: 8px;">
                <mat-spinner diameter="16"></mat-spinner>
                <span>Processing...</span>
              </div>
            </div>
          }
        </div>

        <!-- Input area -->
        <div class="chat-input-area">
          <mat-form-field style="flex: 1;" appearance="outline">
            <mat-label>Type your message...</mat-label>
            <textarea
              matInput
              [(ngModel)]="inputText"
              (keydown.enter)="onEnterKey($any($event))"
              [disabled]="isProcessing || !isConnected"
              rows="2"
              placeholder="Press Enter to send, Shift+Enter for new line">
            </textarea>
          </mat-form-field>

          <button
            mat-fab
            color="primary"
            (click)="sendMessage()"
            [disabled]="!inputText.trim() || isProcessing || !isConnected"
            matTooltip="Send message">
            <mat-icon>send</mat-icon>
          </button>
        </div>
      </div>
    </div>
  `,
  styles: [`
    .connection-bar {
      display: flex;
      align-items: center;
      gap: 8px;
      padding: 8px 16px;
      font-size: 12px;
      font-weight: 500;
      border-bottom: 1px solid rgba(36, 48, 80, 0.6);

      &.connected {
        background: rgba(34, 197, 94, 0.08);
        color: #4ade80;
        border-bottom-color: rgba(34, 197, 94, 0.2);
      }

      &.disconnected {
        background: rgba(245, 158, 11, 0.08);
        color: #fbbf24;
        border-bottom-color: rgba(245, 158, 11, 0.2);
      }
    }

    .model-chip {
      margin-left: auto;
      background: rgba(200, 146, 42, 0.12);
      border: 1px solid rgba(200, 146, 42, 0.3);
      border-radius: 12px;
      padding: 2px 10px;
      font-size: 11px;
      font-family: 'JetBrains Mono', monospace;
      display: flex;
      align-items: center;
      gap: 4px;
      color: #e8a83a;
    }

    .empty-chat {
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      height: 100%;
      color: #4a5568;
      gap: 12px;

      p {
        font-size: 14px;
        margin: 0;
        color: #8892b0;
        letter-spacing: 0.3px;
      }
    }
  `]
})
export class ChatComponent implements OnInit, OnDestroy, AfterViewChecked {
  @ViewChild('messagesContainer') private readonly messagesContainer!: ElementRef;

  messages: ChatMessage[] = [];
  inputText = '';
  isConnected = false;
  isProcessing = false;
  activeModel = '';

  private readonly subscriptions: Subscription[] = [];

  constructor(private readonly llmWsService: LlmWebSocketService) {}

  ngOnInit(): void {
    // Connect to backend
    this.llmWsService.connect('/ws');

    // Subscribe to connection status, active model changes, and messages
    this.subscriptions.push(
      this.llmWsService.connected$.subscribe(connected => {
        this.isConnected = connected;
      }),
      this.llmWsService.activeModel$.subscribe(model => {
        this.activeModel = model;
      }),
      this.llmWsService.messages$.subscribe((msg: LlmMessage) => {
        this.handleLlmMessage(msg);
      })
    );
  }

  ngOnDestroy(): void {
    this.subscriptions.forEach(s => s.unsubscribe());
    this.llmWsService.disconnect();
  }

  ngAfterViewChecked(): void {
    this.scrollToBottom();
  }

  onEnterKey(event: KeyboardEvent): void {
    if (!event.shiftKey) {
      event.preventDefault();
      this.sendMessage();
    }
  }

  sendMessage(): void {
    const text = this.inputText.trim();
    if (!text || this.isProcessing || !this.isConnected) {
      return;
    }

    // Add user message
    this.messages.push({
      type: 'user',
      content: text,
      timestamp: new Date()
    });

    this.inputText = '';
    this.isProcessing = true;

    // Send to backend via WebSocket
    this.llmWsService.sendPrompt(text);
  }

  private handleLlmMessage(msg: LlmMessage): void {
    switch (msg.type) {
      case 'status':
        // Show status messages inline (optional - could be filtered)
        if (msg.message !== 'Processing your request...') {
          this.messages.push({
            type: 'status',
            content: msg.message,
            timestamp: new Date()
          });
        }
        break;

      case 'response':
        this.isProcessing = false;
        this.messages.push({
          type: 'assistant',
          content: msg.message,
          timestamp: new Date()
        });
        break;

      case 'error':
        this.isProcessing = false;
        this.messages.push({
          type: 'error',
          content: msg.message,
          timestamp: new Date()
        });
        break;
    }
  }

  private scrollToBottom(): void {
    try {
      const el = this.messagesContainer?.nativeElement;
      if (el) {
        el.scrollTop = el.scrollHeight;
      }
    } catch (err) {
      console.error('Failed to scroll chat to bottom:', err);
    }
  }
}
