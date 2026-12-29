import '@testing-library/jest-dom/vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';

const mockUseAuth = vi.fn();
const mockApiGet = vi.fn();
const mockApiPost = vi.fn();
const mockApiPatch = vi.fn();

vi.mock('../../context/AuthContext', () => ({
  useAuth: () => mockUseAuth(),
}));

vi.mock('../../api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../api/client')>();
  return {
    ...actual,
    api: {
      get: (...args: unknown[]) => mockApiGet(...args),
      post: (...args: unknown[]) => mockApiPost(...args),
      put: vi.fn(),
      patch: (...args: unknown[]) => mockApiPatch(...args),
      del: vi.fn(),
    },
  };
});

vi.mock('../../components/EChartBox', () => ({
  EChartBox: () => <div data-testid="mock-echart" />,
}));

import { DashboardPage } from '../DashboardPage';
import { DevicesPage } from '../DevicesPage';
import { RulesPage } from '../RulesPage';
import { PipelinePage } from '../PipelinePage';

describe('DashboardPage honest metric and error rendering', () => {
  afterEach(() => {
    cleanup();
    vi.clearAllMocks();
  });

  it('renders -- for null temps, valid negative temperatures, and 未上报 for UNKNOWN devices', async () => {
    mockApiGet.mockImplementation(async (url: string) => {
      if (url === '/api/v1/dashboard/summary') {
        return {
          serverTime: Date.now(),
          totalDevices: 2,
          onlineDevices: 1,
          offlineDevices: 0,
          maintenanceDevices: 0,
          latestDataAt: Date.now(),
          avgTempC: null,
          maxTempC: -12.5,
          totalGpuPowerW: 500,
          reportingGpus: 8,
          activeAlarms: 0,
          criticalAlarms: 0,
          slopeWarnings: 0,
          unclaimedAlarms: 0,
        };
      }
      if (url.startsWith('/api/v1/dashboard/trends')) {
        return { minutes: 30, intervalSec: 15, points: [] };
      }
      if (url === '/api/v1/dashboard/rack-health') {
        return [
          {
            id: 'rack-1',
            code: 'A01',
            name: 'Rack A01',
            room: 'DC-A',
            ratedPowerKw: 40,
            coolingType: 'LIQUID',
            devices: [
              {
                id: 'd1',
                name: 'GPU-UNKNOWN',
                connectivityStatus: 'UNKNOWN',
                healthStatus: 'UNKNOWN',
                monitoringStatus: 'ENABLED',
                maxTempC: null,
                maxSlope: null,
              },
              {
                id: 'd2',
                name: 'GPU-COLD',
                connectivityStatus: 'ONLINE',
                healthStatus: 'NORMAL',
                monitoringStatus: 'ENABLED',
                maxTempC: -12.5,
                maxSlope: 0,
              },
            ],
          },
        ];
      }
      return { items: [], total: 0, page: 1, size: 8 };
    });

    render(
      <DashboardPage
        refreshSignal={0}
        onDrillDevices={vi.fn()}
        onDrillAlarms={vi.fn()}
        onOpenDevice={vi.fn()}
        onOpenAlarm={vi.fn()}
      />,
    );

    await waitFor(() => expect(screen.getByText('GPU-UNKNOWN')).toBeInTheDocument());
    expect(screen.getAllByText('-12.5°C').length).toBeGreaterThanOrEqual(2);
    expect(screen.getByText('平均：--')).toBeInTheDocument();
    expect(screen.getByText('未上报')).toBeInTheDocument();
    expect(screen.getByText('--')).toBeInTheDocument();
  });

  it('renders 采集失败 and retry button on API failure instead of green 当前无活跃告警', async () => {
    mockApiGet.mockRejectedValue(new Error('backend unreachable'));

    render(
      <DashboardPage
        refreshSignal={0}
        onDrillDevices={vi.fn()}
        onDrillAlarms={vi.fn()}
        onOpenDevice={vi.fn()}
        onOpenAlarm={vi.fn()}
      />,
    );

    await waitFor(() => expect(screen.getByRole('alert')).toHaveTextContent('采集失败：backend unreachable'));
    expect(screen.queryByText('当前无活跃告警')).not.toBeInTheDocument();
    expect(screen.getAllByRole('button', { name: '重试' }).length).toBeGreaterThanOrEqual(1);
  });

  it('renders -- for null totalGpuPowerW instead of 0.0 kW', async () => {
    mockApiGet.mockImplementation(async (url: string) => {
      if (url === '/api/v1/dashboard/summary') {
        return {
          serverTime: Date.now(),
          totalDevices: 1,
          onlineDevices: 1,
          offlineDevices: 0,
          maintenanceDevices: 0,
          latestDataAt: null,
          avgTempC: null,
          maxTempC: null,
          totalGpuPowerW: null,
          reportingGpus: 0,
          activeAlarms: 0,
          criticalAlarms: 0,
          slopeWarnings: 0,
          unclaimedAlarms: 0,
        };
      }
      if (url.startsWith('/api/v1/dashboard/trends')) {
        return { minutes: 30, intervalSec: 15, points: [] };
      }
      if (url === '/api/v1/dashboard/rack-health') return [];
      return { items: [], total: 0, page: 1, size: 8 };
    });

    render(
      <DashboardPage
        refreshSignal={0}
        onDrillDevices={vi.fn()}
        onDrillAlarms={vi.fn()}
        onOpenDevice={vi.fn()}
        onOpenAlarm={vi.fn()}
      />,
    );

    await waitFor(() => expect(screen.getByText('在线 GPU 合计功耗')).toBeInTheDocument());
    expect(screen.queryByText('0.0')).not.toBeInTheDocument();
    expect(screen.getByText(/上报卡数：0 张/)).toBeInTheDocument();
  });
});

describe('DevicesPage clearRack & page-scoped selection', () => {
  afterEach(() => {
    cleanup();
    vi.clearAllMocks();
  });

  it('sends clearRack: true when clearing an existing rack and drops off-page selections on page change', async () => {
    mockUseAuth.mockReturnValue({ isAdmin: true });
    mockApiPatch.mockResolvedValue({});

    const makeDevice = (id: string, name: string, rackId: string | null) => ({
      id,
      name,
      rackId,
      rackCode: rackId ? 'A01' : null,
      unitRange: 'U1-U4',
      ipAddress: '10.18.1.10',
      gpuModel: 'H100 SXM5',
      gpuCount: 8,
      driverVersion: '560.35.03',
      samplingIntervalSec: 1,
      offlineTimeoutSec: 30,
      connectivityStatus: 'ONLINE',
      healthStatus: 'NORMAL',
      monitoringStatus: 'ENABLED',
      maintenanceUntil: null,
      maintenanceReason: null,
      suppressCriticalNotify: false,
      lastReceivedAt: Date.now(),
      lastSampledAt: Date.now(),
      notes: '',
      maxTempC: 60.0,
      maxSlope: 0.0,
      totalGpuPowerW: 2200,
      activeAlarmCount: 0,
      createdAt: Date.now(),
    });

    mockApiGet.mockImplementation(async (url: string) => {
      if (url === '/api/v1/racks') {
        return [{ id: 'rack-1', code: 'A01', name: 'Rack A01', room: 'DC-A', ratedPowerKw: 40, coolingType: 'LIQUID', totalUnits: 42, deviceCount: 1, onlineCount: 1, maxTempC: 60, totalGpuPowerW: 2200, gpuPowerUtilizationPct: 5.5, activeAlarmCount: 0, criticalAlarmCount: 0 }];
      }
      if (url.includes('page=1')) {
        return { items: [makeDevice('dev-p1', 'GPU-PAGE-1', 'rack-1')], total: 20, page: 1, size: 15 };
      }
      if (url.includes('page=2')) {
        return { items: [makeDevice('dev-p2', 'GPU-PAGE-2', null)], total: 20, page: 2, size: 15 };
      }
      return { items: [], total: 0, page: 1, size: 15 };
    });

    render(<DevicesPage onOpenDevice={vi.fn()} onToast={vi.fn()} />);
    await waitFor(() => expect(screen.getByText('GPU-PAGE-1')).toBeInTheDocument());

    // Edit device and clear rack
    fireEvent.click(screen.getByRole('button', { name: '编辑设备 GPU-PAGE-1' }));
    const rackSelect = screen.getByLabelText('所属机柜') as HTMLSelectElement;
    fireEvent.change(rackSelect, { target: { value: '' } });
    fireEvent.click(screen.getByRole('button', { name: '保存变更' }));

    await waitFor(() =>
      expect(mockApiPatch).toHaveBeenCalledWith(
        '/api/v1/devices/dev-p1',
        expect.objectContaining({ rackId: null, clearRack: true }),
      ),
    );

    // Select page-1 row, then navigate to page 2 -> batch selection bar must disappear
    fireEvent.click(screen.getByLabelText('选择设备 GPU-PAGE-1'));
    expect(screen.getByText('已选 1 台：')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: '下一页' }));
    await waitFor(() => expect(screen.getByText('GPU-PAGE-2')).toBeInTheDocument());
    expect(screen.queryByText('已选 1 台：')).not.toBeInTheDocument();
  });
});

describe('RulesPage preserves minSpanSec & notification fields', () => {
  afterEach(() => {
    cleanup();
    vi.clearAllMocks();
  });

  it('retains and submits minSpanSec and notification config on THERMAL_SLOPE update', async () => {
    mockUseAuth.mockReturnValue({ isAdmin: true });
    mockApiPatch.mockResolvedValue({});
    mockApiGet.mockImplementation(async (url: string) => {
      if (url === '/api/v1/alarm-rules') {
        return [
          {
            id: 'rule-slope-1',
            name: '全局斜率规则',
            ruleType: 'THERMAL_SLOPE',
            scopeType: 'GLOBAL',
            scopeId: null,
            scopeLabel: '全局默认',
            severity: 'MAJOR',
            enabled: true,
            notifyEnabled: true,
            notifyMinSeverity: 'CRITICAL',
            notifyRepeatMin: 45,
            notifyOnRecovery: false,
            config: {
              windowSec: 20,
              minSpanSec: 12,
              triggerThreshold: 0.4,
              clearThreshold: 0.2,
              triggerConsecutive: 3,
              clearConsecutive: 3,
              minSamples: 5,
            },
            version: 1,
            updatedAt: Date.now(),
          },
        ];
      }
      if (url === '/api/v1/racks') return [];
      return { items: [], total: 0, page: 1, size: 100 };
    });

    render(<RulesPage onToast={vi.fn()} />);
    await waitFor(() => expect(screen.getByText('全局斜率规则')).toBeInTheDocument());

    fireEvent.click(screen.getByRole('button', { name: '编辑规则 全局斜率规则' }));
    const minSpanInput = screen.getByLabelText('最小时间跨度 minSpanSec (s)') as HTMLInputElement;
    expect(minSpanInput.value).toBe('12');

    fireEvent.change(minSpanInput, { target: { value: '14' } });
    fireEvent.click(screen.getByRole('button', { name: '保存并生效' }));

    await waitFor(() =>
      expect(mockApiPatch).toHaveBeenCalledWith(
        '/api/v1/alarm-rules/rule-slope-1',
        expect.objectContaining({
          notifyEnabled: true,
          notifyMinSeverity: 'CRITICAL',
          notifyRepeatMin: 45,
          notifyOnRecovery: false,
          config: expect.objectContaining({
            windowSec: 20,
            minSpanSec: 14,
          }),
        }),
      ),
    );
  });

  it('preserves timeoutMultiplier when editing and saving a DEVICE_OFFLINE rule', async () => {
    mockUseAuth.mockReturnValue({ isAdmin: true });
    mockApiPatch.mockResolvedValue({});
    mockApiGet.mockImplementation(async (url: string) => {
      if (url === '/api/v1/alarm-rules') {
        return [
          {
            id: 'rule-offline-1',
            name: '全局离线规则',
            ruleType: 'DEVICE_OFFLINE',
            scopeType: 'GLOBAL',
            scopeId: null,
            scopeLabel: '全局默认',
            severity: 'WARNING',
            enabled: true,
            notifyEnabled: true,
            notifyMinSeverity: 'WARNING',
            notifyRepeatMin: 30,
            notifyOnRecovery: true,
            config: { timeoutMultiplier: 2.5 },
            version: 1,
            updatedAt: Date.now(),
          },
        ];
      }
      if (url === '/api/v1/racks') return [];
      return { items: [], total: 0, page: 1, size: 100 };
    });

    render(<RulesPage onToast={vi.fn()} />);
    await waitFor(() => expect(screen.getByText(/× 2.5/)).toBeInTheDocument());

    fireEvent.click(screen.getByRole('button', { name: '编辑规则 全局离线规则' }));
    fireEvent.click(screen.getByRole('button', { name: '保存并生效' }));

    await waitFor(() =>
      expect(mockApiPatch).toHaveBeenCalledWith(
        '/api/v1/alarm-rules/rule-offline-1',
        expect.objectContaining({
          config: { timeoutMultiplier: 2.5 },
        }),
      ),
    );
  });
});

describe('PipelinePage explicit Kafka collection failure rendering', () => {
  afterEach(() => {
    cleanup();
    vi.clearAllMocks();
  });

  it('renders 采集失败 when kafka.collectionStatus is ERROR instead of 0', async () => {
    mockApiGet.mockResolvedValue({
      collectedAt: Date.now(),
      ingest: { acceptedTotal: 100, ratePerSec: 10, authFailed: 0, invalidPayload: 0, lastIngestAt: Date.now() },
      kafka: {
        topic: 'thermostream.telemetry.v1',
        dlqTopic: 'thermostream.telemetry.dlq.v1',
        partitions: null,
        lag: null,
        healthy: false,
        consumedTotal: 100,
        consumeRatePerSec: 10,
        dlqSent: 0,
        collectionStatus: 'ERROR',
        errorCode: 'TimeoutException',
        error: '采集失败',
      },
      dedup: { duplicateDropped: 0, outOfOrderCount: 0 },
      slidingWindow: { activeWindows: 8, lastComputeMicros: 50 },
      alarmEngine: { created: 0, merged: 0, recovered: 0 },
      postgres: { batchWrites: 5, rowsWritten: 100, writeFailures: 0, lastBatchSize: 20, lastBatchDurationMs: 4 },
      websocket: { activeConnections: 1, sentEvents: 2, droppedEvents: 0 },
      notifications: { pending: 0, processing: 0, retry: 0, sent: 0, failed: 0, skipped: 0 },
    });

    render(<PipelinePage />);
    await waitFor(() => expect(screen.getByText('2. 消息队列 (Kafka)')).toBeInTheDocument());
    expect(screen.getAllByText('采集失败').length).toBeGreaterThanOrEqual(3);
    expect(screen.getByText('异常详情：TimeoutException')).toBeInTheDocument();
  });
});
