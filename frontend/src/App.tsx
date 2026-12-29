import React, { Suspense, lazy, useCallback, useEffect, useState } from 'react';
import { Loader2 } from 'lucide-react';
import { api } from './api/client';
import { streamWs } from './api/ws';
import { AuthProvider, useAuth } from './context/AuthContext';
import { DashboardSummary, NavPage } from './types/index';

const LoginPage = lazy(() => import('./components/LoginPage').then((m) => ({ default: m.LoginPage })));
const Shell = lazy(() => import('./components/Shell').then((m) => ({ default: m.Shell })));
const DeviceDetailDrawer = lazy(() =>
  import('./components/DeviceDetailDrawer').then((m) => ({ default: m.DeviceDetailDrawer })),
);
const AlarmDetailModal = lazy(() =>
  import('./components/AlarmDetailModal').then((m) => ({ default: m.AlarmDetailModal })),
);
const DashboardPage = lazy(() => import('./pages/DashboardPage').then((m) => ({ default: m.DashboardPage })));
const RacksPage = lazy(() => import('./pages/RacksPage').then((m) => ({ default: m.RacksPage })));
const DevicesPage = lazy(() => import('./pages/DevicesPage').then((m) => ({ default: m.DevicesPage })));
const AlarmsPage = lazy(() => import('./pages/AlarmsPage').then((m) => ({ default: m.AlarmsPage })));
const RulesPage = lazy(() => import('./pages/RulesPage').then((m) => ({ default: m.RulesPage })));
const PipelinePage = lazy(() => import('./pages/PipelinePage').then((m) => ({ default: m.PipelinePage })));
const AuditLogsPage = lazy(() => import('./pages/AuditLogsPage').then((m) => ({ default: m.AuditLogsPage })));

const PageLoader: React.FC<{ label?: string }> = ({ label = '正在加载模块...' }) => (
  <div className="h-full min-h-[240px] w-full flex items-center justify-center text-slate-600 gap-2 text-[14px]">
    <Loader2 className="w-5 h-5 animate-spin text-[#305680]" /> {label}
  </div>
);

const Workspace: React.FC = () => {
  const { user, loading } = useAuth();
  const [page, setPage] = useState<NavPage>('dashboard');
  const [wsConnected, setWsConnected] = useState(false);
  const [summary, setSummary] = useState<DashboardSummary | null>(null);
  const [refreshSignal, setRefreshSignal] = useState(0);
  const [selectedDeviceId, setSelectedDeviceId] = useState<string | null>(null);
  const [selectedAlarmId, setSelectedAlarmId] = useState<string | null>(null);
  const [deviceFilter, setDeviceFilter] = useState<{ connectivityStatus?: string; rackId?: string }>({});
  const [alarmFilter, setAlarmFilter] = useState<{ severity?: string; status?: string }>({});
  const [toast, setToast] = useState<string | null>(null);

  const showToast = useCallback((msg: string) => {
    setToast(msg);
    window.setTimeout(() => setToast((prev) => (prev === msg ? null : prev)), 3200);
  }, []);

  const loadSummary = useCallback(
    async (signal?: AbortSignal) => {
      if (!user) return;
      try {
        const s = await api.get<DashboardSummary>('/api/v1/dashboard/summary', { signal });
        if (!signal?.aborted) setSummary(s);
      } catch {
        // ignore aborted or transient polling failures; 401 is handled by onUnauthorized
      }
    },
    [user],
  );

  useEffect(() => {
    if (!user) {
      setSummary(null);
      setSelectedDeviceId(null);
      setSelectedAlarmId(null);
      return;
    }
    const ctrl = new AbortController();
    loadSummary(ctrl.signal);
    const timer = window.setInterval(() => loadSummary(ctrl.signal), 5000);
    const unsubConn = streamWs.onConnectionChange(setWsConnected);
    streamWs.subscribe('global-alarms', 'ALARMS');
    streamWs.subscribe('global-dashboard', 'DASHBOARD');
    const unsubMsg = streamWs.onMessage((msg) => {
      if (['ALARM_CREATED', 'ALARM_UPDATED', 'ALARM_CLEARED', 'DEVICE_STATUS_CHANGED'].includes(msg.type)) {
        setRefreshSignal((s) => s + 1);
        loadSummary(ctrl.signal);
      }
    });
    return () => {
      ctrl.abort();
      window.clearInterval(timer);
      unsubConn();
      unsubMsg();
      streamWs.unsubscribe('global-alarms');
      streamWs.unsubscribe('global-dashboard');
    };
  }, [user, loadSummary]);

  if (loading) {
    return (
      <div className="h-screen w-screen flex items-center justify-center bg-[#eeeeee] text-slate-600 gap-2 text-[14px]">
        <Loader2 className="w-5 h-5 animate-spin text-[#305680]" /> 正在校验会话...
      </div>
    );
  }

  if (!user) {
    return (
      <Suspense fallback={<PageLoader label="正在加载登录页..." />}>
        <LoginPage />
      </Suspense>
    );
  }

  const navigate = (next: NavPage) => {
    if (next === 'devices') setDeviceFilter({});
    if (next === 'alarms') setAlarmFilter({});
    setPage(next);
  };

  return (
    <Suspense fallback={<PageLoader label="正在加载工作台..." />}>
      <Shell
        page={page}
        onNavigate={navigate}
        activeAlarmCount={summary?.activeAlarms ?? 0}
        criticalCount={summary?.criticalAlarms ?? 0}
        wsConnected={wsConnected}
        latestDataAt={summary?.latestDataAt ?? null}
      >
        <Suspense fallback={<PageLoader />}>
          {page === 'dashboard' && (
            <DashboardPage
              refreshSignal={refreshSignal}
              onDrillDevices={(f) => {
                setDeviceFilter(f);
                setPage('devices');
              }}
              onDrillAlarms={(f) => {
                setAlarmFilter(f);
                setPage('alarms');
              }}
              onOpenDevice={setSelectedDeviceId}
              onOpenAlarm={setSelectedAlarmId}
            />
          )}
          {page === 'racks' && (
            <RacksPage
              onOpenRackDevices={(rackId) => {
                setDeviceFilter({ rackId });
                setPage('devices');
              }}
              onToast={showToast}
            />
          )}
          {page === 'devices' && (
            <DevicesPage
              key={`${deviceFilter.rackId ?? ''}-${deviceFilter.connectivityStatus ?? ''}`}
              initialRackId={deviceFilter.rackId}
              initialConnectivity={deviceFilter.connectivityStatus}
              onOpenDevice={setSelectedDeviceId}
              onToast={showToast}
            />
          )}
          {page === 'alarms' && (
            <AlarmsPage
              key={`${alarmFilter.severity ?? ''}-${alarmFilter.status ?? ''}`}
              initialSeverity={alarmFilter.severity}
              initialStatus={alarmFilter.status}
              refreshSignal={refreshSignal}
              onOpenAlarm={setSelectedAlarmId}
              onOpenDevice={setSelectedDeviceId}
              onToast={showToast}
            />
          )}
          {page === 'rules' && <RulesPage onToast={showToast} />}
          {page === 'pipeline' && <PipelinePage />}
          {page === 'audit' && <AuditLogsPage />}
        </Suspense>

        {selectedDeviceId && (
          <Suspense fallback={null}>
            <DeviceDetailDrawer
              key={selectedDeviceId}
              deviceId={selectedDeviceId}
              onClose={() => setSelectedDeviceId(null)}
              onOpenAlarm={(id) => {
                setSelectedDeviceId(null);
                setSelectedAlarmId(id);
              }}
              onChanged={() => {
                setRefreshSignal((s) => s + 1);
                loadSummary();
              }}
              onToast={showToast}
            />
          </Suspense>
        )}

        {selectedAlarmId && (
          <Suspense fallback={null}>
            <AlarmDetailModal
              key={selectedAlarmId}
              alarmId={selectedAlarmId}
              onClose={() => setSelectedAlarmId(null)}
              onChanged={() => {
                setRefreshSignal((s) => s + 1);
                loadSummary();
              }}
              onOpenDevice={setSelectedDeviceId}
              onToast={showToast}
            />
          </Suspense>
        )}

        {toast && (
          <div className="fixed bottom-5 right-5 z-[60] px-4 py-2.5 rounded shadow-lg bg-[#223e5d] text-white text-[13px] animate-fade-in">
            {toast}
          </div>
        )}
      </Shell>
    </Suspense>
  );
};

export const App: React.FC = () => (
  <AuthProvider>
    <Workspace />
  </AuthProvider>
);

export default App;
