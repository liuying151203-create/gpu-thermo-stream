export type UserRole = 'ADMIN' | 'OPERATOR' | 'VIEWER';

export interface AuthUser {
  id: string;
  username: string;
  displayName: string;
  role: UserRole;
}

export interface AssigneeUser {
  id: string;
  username: string;
  displayName: string;
  role: UserRole;
}

export type ConnectivityStatus = 'ONLINE' | 'OFFLINE' | 'UNKNOWN';
export type HealthStatus = 'NORMAL' | 'WARNING' | 'CRITICAL' | 'UNKNOWN';
export type MonitoringStatus = 'ENABLED' | 'DISABLED' | 'MAINTENANCE';

export type AlarmSeverity = 'CRITICAL' | 'MAJOR' | 'MINOR' | 'WARNING' | 'INDETERMINATE';
export type AlarmStatus = 'ACTIVE_UNACK' | 'ACTIVE_ACK' | 'CLEARED_UNACK' | 'CLEARED_ACK';
export type RuleType = 'HIGH_TEMPERATURE' | 'THERMAL_SLOPE' | 'DEVICE_OFFLINE';
export type ScopeType = 'GLOBAL' | 'RACK' | 'DEVICE';

export interface PageResponse<T> {
  items: T[];
  total: number;
  page: number;
  size: number;
}

export interface RackItem {
  id: string;
  code: string;
  name: string;
  room: string;
  ratedPowerKw: number;
  coolingType: 'AIR' | 'LIQUID' | 'HYBRID';
  totalUnits: number;
  notes?: string;
  deviceCount: number;
  onlineCount: number;
  maxTempC: number | null;
  totalGpuPowerW: number | null;
  gpuPowerUtilizationPct: number | null;
  activeAlarmCount: number;
  criticalAlarmCount: number;
}

export interface DeviceItem {
  id: string;
  name: string;
  rackId: string | null;
  rackCode: string | null;
  unitRange: string | null;
  ipAddress: string | null;
  gpuModel: string;
  gpuCount: number;
  driverVersion: string | null;
  samplingIntervalSec: number;
  offlineTimeoutSec: number;
  connectivityStatus: ConnectivityStatus;
  healthStatus: HealthStatus;
  monitoringStatus: MonitoringStatus;
  maintenanceUntil: number | null;
  maintenanceReason: string | null;
  suppressCriticalNotify: boolean;
  lastReceivedAt: number | null;
  lastSampledAt: number | null;
  notes: string | null;
  maxTempC: number | null;
  maxSlope: number | null;
  totalGpuPowerW: number | null;
  activeAlarmCount: number;
  createdAt: number;
}

export interface PatchDevicePayload {
  rackId?: string | null;
  clearRack?: boolean;
  unitRange?: string;
  ipAddress?: string;
  gpuModel?: string;
  driverVersion?: string;
  samplingIntervalSec?: number;
  offlineTimeoutSec?: number;
  monitoringStatus?: 'ENABLED' | 'DISABLED';
  notes?: string;
}

export interface GpuLatest {
  gpuId: string;
  gpuUuid: string;
  gpuIndex: number;
  model: string | null;
  sampledAt: number | null;
  receivedAt: number | null;
  temperatureC: number | null;
  powerW: number | null;
  memoryUsedPct: number | null;
  fanRpm: number | null;
  slopeCPerSec: number | null;
  sequenceNo: number | null;
}

export interface DeviceCredentialItem {
  id: string;
  tokenPrefix: string;
  status: 'ACTIVE' | 'REVOKED';
  createdAt: number | null;
  revokedAt: number | null;
  lastUsedAt: number | null;
}

export interface HistoryPoint {
  ts: number;
  tempMin: number;
  tempMax: number;
  tempAvg: number;
  slopeMax: number | null;
  slopeAvg: number | null;
  powerAvg: number;
  memoryAvg: number | null;
  samples: number;
}

export interface TelemetryHistoryResponse {
  deviceId: string;
  gpuId: string | null;
  from: number;
  to: number;
  intervalMs: number;
  aggregation: string;
  points: HistoryPoint[];
}

export interface AlarmRuleItem {
  id: string;
  name: string;
  ruleType: RuleType;
  scopeType: ScopeType;
  scopeId: string | null;
  scopeLabel: string;
  severity: AlarmSeverity;
  enabled: boolean;
  notifyEnabled: boolean;
  notifyMinSeverity: AlarmSeverity;
  notifyRepeatMin: number;
  notifyOnRecovery: boolean;
  config: Record<string, number>;
  version: number;
  updatedAt: number;
}

export interface AlarmItem {
  id: string;
  fingerprint: string;
  deviceId: string;
  gpuId: string | null;
  ruleId: string | null;
  ruleType: RuleType;
  severity: AlarmSeverity;
  status: AlarmStatus;
  title: string;
  deviceName: string;
  rackCode: string | null;
  gpuLabel: string | null;
  ruleName: string;
  ruleVersion: number;
  ruleConfigSnapshot: Record<string, number>;
  startedAt: number;
  lastTriggeredAt: number;
  occurrenceCount: number;
  triggerTempC: number | null;
  peakTempC: number | null;
  currentTemp?: number | null;
  triggerSlope: number | null;
  peakSlope: number | null;
  relatedAlarmId: string | null;
  leadTimeSec: number | null;
  assigneeId: string | null;
  assigneeName: string | null;
  assignedAt: number | null;
  ackAt: number | null;
  ackByName: string | null;
  clearedAt: number | null;
  clearedByName: string | null;
  clearReason: string | null;
  actionVersion: number;
  suppressed: boolean;
}

export interface AlarmEventItem {
  id: string;
  eventType: string;
  actorName: string;
  message: string;
  createdAt: number;
}

export interface AlarmCurveResponse {
  alarmId: string;
  startedAt: number;
  clearedAt: number | null;
  peakTempC: number | null;
  ruleType: RuleType;
  ruleConfig: Record<string, number>;
  points: { ts: number; temperatureC: number; slopeCPerSec: number | null; powerW: number }[];
}

export interface DashboardSummary {
  serverTime: number;
  totalDevices: number;
  onlineDevices: number;
  offlineDevices: number;
  maintenanceDevices: number;
  latestDataAt: number | null;
  avgTempC: number | null;
  maxTempC: number | null;
  totalGpuPowerW: number | null;
  reportingGpus: number;
  activeAlarms: number;
  criticalAlarms: number;
  slopeWarnings: number;
  unclaimedAlarms: number;
}

export interface DashboardTrends {
  minutes: number;
  intervalSec: number;
  points: { ts: number; avgTempC: number; maxTempC: number; maxSlope: number | null }[];
}

export interface RackHealthItem {
  id: string;
  code: string;
  name: string;
  room: string;
  ratedPowerKw: number;
  coolingType: string;
  devices: {
    id: string;
    name: string;
    connectivityStatus: ConnectivityStatus;
    healthStatus: HealthStatus;
    monitoringStatus: MonitoringStatus;
    maxTempC: number | null;
    maxSlope: number | null;
  }[];
}

export interface PipelineStatus {
  collectedAt: number;
  ingest: {
    acceptedTotal: number;
    ratePerSec: number;
    authFailed: number;
    invalidPayload: number;
    lastIngestAt: number | null;
  };
  kafka: {
    topic: string;
    dlqTopic: string;
    partitions: number | null;
    lag: number | null;
    healthy: boolean;
    consumedTotal: number;
    consumeRatePerSec: number;
    dlqSent: number;
    error?: string;
    collectionStatus?: 'OK' | 'ERROR';
    lastSuccessfulAt?: string | null;
    errorCode?: string | null;
  };
  dedup: { duplicateDropped: number; outOfOrderCount: number };
  slidingWindow: { activeWindows: number; lastComputeMicros: number };
  alarmEngine: { created: number; merged: number; recovered: number };
  postgres: {
    batchWrites: number;
    rowsWritten: number;
    writeFailures: number;
    lastBatchSize: number;
    lastBatchDurationMs: number;
  };
  websocket: { activeConnections: number; sentEvents: number; droppedEvents: number };
  notifications: {
    pending: number;
    processing?: number;
    retry?: number;
    sent: number;
    failed: number;
    skipped: number;
  };
}

export interface AuditLogItem {
  id: string;
  actorName: string;
  action: string;
  entityType: string;
  entityId: string | null;
  entityName: string | null;
  result: 'SUCCESS' | 'FAILURE';
  clientIp: string | null;
  before: unknown;
  after: unknown;
  createdAt: number;
}

export type NavPage = 'dashboard' | 'racks' | 'devices' | 'alarms' | 'rules' | 'pipeline' | 'audit';

export const SEVERITY_META: Record<AlarmSeverity, { label: string; color: string; bg: string; border: string }> = {
  CRITICAL: { label: '严重', color: 'rgb(209, 39, 48)', bg: 'rgba(209, 39, 48, 0.08)', border: 'rgba(209, 39, 48, 0.28)' },
  MAJOR: { label: '主要', color: 'rgb(246, 103, 22)', bg: 'rgba(246, 103, 22, 0.08)', border: 'rgba(246, 103, 22, 0.28)' },
  MINOR: { label: '次要', color: '#a16207', bg: 'rgba(250, 164, 5, 0.1)', border: 'rgba(250, 164, 5, 0.35)' },
  WARNING: { label: '预警', color: '#854d0e', bg: 'rgba(242, 218, 5, 0.14)', border: 'rgba(217, 180, 0, 0.38)' },
  INDETERMINATE: { label: '未确定', color: '#475569', bg: 'rgba(100,116,139,0.08)', border: 'rgba(100,116,139,0.22)' },
};

export const ALARM_STATUS_META: Record<AlarmStatus, { label: string; color: string; bg: string }> = {
  ACTIVE_UNACK: { label: '活动中 · 未确认', color: '#b91c1c', bg: 'rgba(209,39,48,0.08)' },
  ACTIVE_ACK: { label: '活动中 · 已确认', color: '#c2410c', bg: 'rgba(246,103,22,0.08)' },
  CLEARED_UNACK: { label: '已清除 · 未确认', color: '#305680', bg: 'rgba(48,86,128,0.09)' },
  CLEARED_ACK: { label: '已清除 · 已确认', color: '#15803d', bg: 'rgba(22,163,74,0.09)' },
};

export const RULE_TYPE_LABELS: Record<RuleType, string> = {
  HIGH_TEMPERATURE: '静态高温阈值',
  THERMAL_SLOPE: '快速温升斜率 (ΔT/Δt)',
  DEVICE_OFFLINE: '设备心跳超时离线',
};

export const COOLING_LABELS: Record<string, string> = {
  AIR: '风冷',
  LIQUID: '液冷',
  HYBRID: '混合制冷',
};

export const CLEAR_REASON_LABELS: Record<string, string> = {
  AUTO_RECOVERY: '满足恢复条件自动清除',
  MANUAL_CLEAR: '运维手动清除',
  RULE_DISABLED: '规则停用/删除自动清除',
  DEVICE_ARCHIVED: '设备归档自动清除',
};
