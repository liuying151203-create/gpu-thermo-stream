import '@testing-library/jest-dom/vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from '../../api/client';

const mockUseAuth = vi.fn();
const mockApiGet = vi.fn();
const mockApiPost = vi.fn();
const mockApiPut = vi.fn();
const mockApiDel = vi.fn();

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
      put: (...args: unknown[]) => mockApiPut(...args),
      patch: vi.fn(),
      del: (...args: unknown[]) => mockApiDel(...args),
    },
  };
});

vi.mock('../../api/ws', () => ({
  streamWs: {
    subscribe: vi.fn(),
    unsubscribe: vi.fn(),
    onMessage: vi.fn(() => () => {}),
  },
}));

vi.mock('../EChartBox', () => ({
  EChartBox: ({ height }: { height?: number }) => <div data-testid="mock-echart" data-height={height} />,
}));

import { LoginPage } from '../LoginPage';
import { DeviceDetailDrawer } from '../DeviceDetailDrawer';
import { AlarmDetailModal } from '../AlarmDetailModal';

describe('LoginPage honesty & auth form', () => {
  afterEach(() => {
    cleanup();
    vi.clearAllMocks();
  });

  it('has empty password field, zero preset quick-login buttons, and trims username on submit', async () => {
    const loginFn = vi.fn().mockResolvedValue(undefined);
    const clearExpired = vi.fn();
    mockUseAuth.mockReturnValue({
      login: loginFn,
      sessionExpired: true,
      clearSessionExpired: clearExpired,
    });

    render(<LoginPage />);

    const usernameInput = screen.getByLabelText('账号') as HTMLInputElement;
    const passwordInput = screen.getByLabelText('密码') as HTMLInputElement;
    expect(usernameInput.value).toBe('');
    expect(passwordInput.value).toBe('');
    expect(screen.getByText('会话已过期，请重新登录')).toBeInTheDocument();

    // No preset demo role login buttons should exist
    const buttons = screen.getAllByRole('button');
    expect(buttons).toHaveLength(1);
    expect(buttons[0]).toHaveTextContent('登 录');

    fireEvent.change(usernameInput, { target: { value: '  admin  ' } });
    fireEvent.change(passwordInput, { target: { value: 'admin123' } });
    fireEvent.click(buttons[0]);

    await waitFor(() => expect(loginFn).toHaveBeenCalledWith('admin', 'admin123'));
    expect(clearExpired).toHaveBeenCalled();
  });
});

describe('DeviceDetailDrawer RBAC and switch/abort safety', () => {
  beforeEach(() => {
    mockApiGet.mockReset();
  });

  afterEach(() => {
    cleanup();
    vi.clearAllMocks();
  });

  it('skips /credentials fetch and hides credentials tab when !isAdmin', async () => {
    mockUseAuth.mockReturnValue({ isAdmin: false, canOperate: true });
    mockApiGet.mockImplementation(async (url: string) => {
      if (url.endsWith('/telemetry/latest')) return [];
      if (url.endsWith('/effective-rules')) return [];
      if (url.startsWith('/api/v1/alarms')) return { items: [], total: 0, page: 1, size: 20 };
      return {
        id: 'dev-1',
        name: 'GPU-A01-01',
        rackId: null,
        rackCode: 'A01',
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
        notes: null,
        maxTempC: 62.5,
        maxSlope: 0.01,
        totalGpuPowerW: 2400,
        activeAlarmCount: 0,
        createdAt: Date.now(),
      };
    });

    render(
      <DeviceDetailDrawer
        deviceId="dev-1"
        onClose={vi.fn()}
        onOpenAlarm={vi.fn()}
        onChanged={vi.fn()}
        onToast={vi.fn()}
      />,
    );

    await waitFor(() => expect(screen.getByText('GPU-A01-01')).toBeInTheDocument());
    expect(screen.queryByText('访问凭据')).not.toBeInTheDocument();
    const calledUrls = mockApiGet.mock.calls.map(([u]) => u as string);
    expect(calledUrls.some((u) => u.includes('/credentials'))).toBe(false);
  });

  it('aborts prior device requests and clears stale state when switching deviceId', async () => {
    mockUseAuth.mockReturnValue({ isAdmin: true, canOperate: true });
    const capturedSignals: AbortSignal[] = [];

    mockApiGet.mockImplementation((url: string, opts?: { signal?: AbortSignal }) => {
      if (opts?.signal) capturedSignals.push(opts.signal);
      if (url === '/api/v1/devices/dev-1') {
        return new Promise(() => {
          // keep dev-1 pending to verify abort on switch
        });
      }
      if (url === '/api/v1/devices/dev-2') {
        return Promise.resolve({
          id: 'dev-2',
          name: 'GPU-B01-02',
          rackId: null,
          rackCode: 'B01',
          unitRange: 'U5-U8',
          ipAddress: '10.18.1.12',
          gpuModel: 'A100 80G',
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
          notes: null,
          maxTempC: 59.0,
          maxSlope: 0.0,
          totalGpuPowerW: 2100,
          activeAlarmCount: 0,
          createdAt: Date.now(),
        });
      }
      if (url.startsWith('/api/v1/alarms')) return Promise.resolve({ items: [], total: 0, page: 1, size: 20 });
      return Promise.resolve([]);
    });

    const { rerender } = render(
      <DeviceDetailDrawer
        deviceId="dev-1"
        onClose={vi.fn()}
        onOpenAlarm={vi.fn()}
        onChanged={vi.fn()}
        onToast={vi.fn()}
      />,
    );

    expect(capturedSignals.length).toBeGreaterThan(0);
    expect(capturedSignals.every((s) => !s.aborted)).toBe(true);

    rerender(
      <DeviceDetailDrawer
        deviceId="dev-2"
        onClose={vi.fn()}
        onOpenAlarm={vi.fn()}
        onChanged={vi.fn()}
        onToast={vi.fn()}
      />,
    );

    expect(capturedSignals[0].aborted).toBe(true);
    await waitFor(() => expect(screen.getByText('GPU-B01-02')).toBeInTheDocument());
    expect(screen.getByText('访问凭据')).toBeInTheDocument();
  });

  it('renders 采集失败 and retry button on tab fetch errors instead of empty-state text', async () => {
    mockUseAuth.mockReturnValue({ isAdmin: true, canOperate: true });
    mockApiGet.mockImplementation(async (url: string) => {
      if (url === '/api/v1/devices/dev-err') {
        return {
          id: 'dev-err',
          name: 'GPU-ERR-01',
          rackId: null,
          rackCode: 'A01',
          unitRange: 'U1-U4',
          ipAddress: '10.18.1.99',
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
          notes: null,
          maxTempC: 60.0,
          maxSlope: 0.0,
          totalGpuPowerW: 2000,
          activeAlarmCount: 0,
          createdAt: Date.now(),
        };
      }
      if (url.endsWith('/telemetry/latest')) return [];
      throw new ApiError(500, 'INTERNAL_ERROR', '服务异常');
    });

    render(
      <DeviceDetailDrawer
        deviceId="dev-err"
        onClose={vi.fn()}
        onOpenAlarm={vi.fn()}
        onChanged={vi.fn()}
        onToast={vi.fn()}
      />,
    );

    await waitFor(() => expect(screen.getByText('GPU-ERR-01')).toBeInTheDocument());

    fireEvent.click(screen.getByRole('button', { name: /关联告警/ }));
    await waitFor(() => expect(screen.getByRole('alert')).toHaveTextContent('采集失败：服务异常'));
    expect(screen.queryByText('该设备暂无告警记录')).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: /生效规则/ }));
    await waitFor(() => expect(screen.getByRole('alert')).toHaveTextContent('采集失败：服务异常'));
    expect(screen.queryByText('暂无匹配的生效规则')).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: /访问凭据/ }));
    await waitFor(() => expect(screen.getByRole('alert')).toHaveTextContent('采集失败：服务异常'));
    expect(screen.getByText('凭据列表采集失败')).toBeInTheDocument();
  });
});

describe('AlarmDetailModal null temperature & 409 conflict handling', () => {
  afterEach(() => {
    cleanup();
    vi.clearAllMocks();
  });

  it('renders -- for null triggerTempC/peakTempC and reloads on 409 claim conflict', async () => {
    mockUseAuth.mockReturnValue({ canOperate: true });
    let version = 2;

    mockApiGet.mockImplementation(async (url: string) => {
      if (url === '/api/v1/alarms/alarm-offline') {
        return {
          id: 'alarm-offline',
          fingerprint: 'fp-offline',
          deviceId: 'dev-1',
          gpuId: null,
          ruleId: 'rule-3',
          ruleType: 'DEVICE_OFFLINE',
          severity: 'WARNING',
          status: 'ACTIVE_UNACK',
          title: '设备心跳超时离线',
          deviceName: 'GPU-A01-01',
          rackCode: 'A01',
          gpuLabel: null,
          ruleName: '全局设备心跳超时离线告警',
          ruleVersion: 1,
          ruleConfigSnapshot: { timeoutMultiplier: 1.0 },
          startedAt: Date.now() - 60_000,
          lastTriggeredAt: Date.now(),
          occurrenceCount: 1,
          triggerTempC: null,
          peakTempC: null,
          triggerSlope: null,
          peakSlope: null,
          relatedAlarmId: null,
          leadTimeSec: null,
          assigneeId: null,
          assigneeName: null,
          assignedAt: null,
          ackAt: null,
          ackByName: null,
          clearedAt: null,
          clearedByName: null,
          clearReason: null,
          actionVersion: version,
          suppressed: false,
        };
      }
      if (url.endsWith('/curve')) {
        return { alarmId: 'alarm-offline', startedAt: Date.now(), clearedAt: null, peakTempC: null, ruleType: 'DEVICE_OFFLINE', ruleConfig: {}, points: [] };
      }
      return [];
    });

    mockApiPost.mockRejectedValueOnce(new ApiError(409, 'ALARM_ALREADY_CLAIMED', '已被其他人认领'));

    const onChanged = vi.fn();
    render(
      <AlarmDetailModal
        alarmId="alarm-offline"
        onClose={vi.fn()}
        onChanged={onChanged}
        onOpenDevice={vi.fn()}
        onToast={vi.fn()}
      />,
    );

    await waitFor(() => expect(screen.getByText('设备心跳超时离线')).toBeInTheDocument());
    expect(screen.getByText('-- / --')).toBeInTheDocument();

    version = 3;
    fireEvent.click(screen.getByRole('button', { name: /认领/ }));

    await waitFor(() => expect(screen.getByRole('alert')).toHaveTextContent('操作冲突 (ALARM_ALREADY_CLAIMED)'));
    expect(onChanged).toHaveBeenCalled();
    // Initial load + reload after 409
    const alarmGetCalls = mockApiGet.mock.calls.filter(([u]) => u === '/api/v1/alarms/alarm-offline');
    expect(alarmGetCalls.length).toBeGreaterThanOrEqual(2);
  });
});
