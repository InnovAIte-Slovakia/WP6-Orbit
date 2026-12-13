import { Injectable } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable } from 'rxjs';

export interface PrometheusIntervalConfig {
  pollIntervalSeconds: number;
}

export interface LokiIntervalConfig {
  pollIntervalSeconds: number;
  orbitAgentPollIntervalSeconds: number;
  liveStreamPollIntervalSeconds: number;
}

export interface TempoIntervalConfig {
  pollIntervalSeconds: number;
}

export interface MonitoringIntervalConfig {
  prometheus: PrometheusIntervalConfig;
  loki: LokiIntervalConfig;
  tempo: TempoIntervalConfig;
}

/**
 * Service for reading and updating monitoring poll-interval settings
 * via the backend {@code /api/monitoring/config} REST endpoint.
 */
@Injectable({ providedIn: 'root' })
export class MonitoringConfigService {

  private readonly baseUrl = '/api/monitoring/config';

  constructor(private readonly http: HttpClient) {}

  /** Fetch the current poll-interval configuration from the backend. */
  getConfig(): Observable<MonitoringIntervalConfig> {
    return this.http.get<MonitoringIntervalConfig>(this.baseUrl);
  }

  /** Update poll-interval settings. Only provided fields are changed. */
  updateConfig(config: Partial<MonitoringIntervalConfig>): Observable<MonitoringIntervalConfig> {
    return this.http.put<MonitoringIntervalConfig>(this.baseUrl, config);
  }
}
