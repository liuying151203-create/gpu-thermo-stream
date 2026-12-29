import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Activity,
  AlertTriangle,
  Copy,
  Info,
  KeyRound,
  RotateCcw,
  SlidersHorizontal,
  Table2,
  Trash2,
  Wrench,
  X,
} from 'lucide-react';
import { api, formatDateTime, formatRelative, formatTime } from '../api/client';
import { streamWs } from '../api/ws';
import { useAuth } from '../context/AuthContext';
import {
  ALARM_STATUS_META,
  AlarmItem,
  DeviceCredentialItem,
  DeviceItem,
  GpuLatest,
  PageResponse,
  RULE_TYPE_LABELS,
  RuleType,
  SEVERITY_META,
  TelemetryHistoryResponse,
} from '../types/index';
import { EChartBox } from './EChartBox';

interface DeviceDetailDrawerProps {
  deviceId: string | null;
  onClose: () => void;
  onOpenAlarm: (alarmId: string) => void;
  onChanged: () => void;
  onToast: (msg: string) => void;
}

type TabId = 'basic' | 'credentials' | 'rules' | 'latest' | 'history' | 'alarms';

export const DeviceDetailDrawer: React.FC<DeviceDetailDrawerProps> = ({
  deviceId,
  onClose,
  onOpenAlarm,
  onChanged,
  onToast,
}) => {
  const { isAdmin } = useAuth();
  const [tab, setTab] = useState<TabId>('latest');
  const [device, setDevice] = useState<DeviceItem | null>(null);
  const [gpus, setGpus] = useState<GpuLatest[]>([]);
  const [creds, setCreds] = useState<DeviceCredentialItem[]>([]);
  const [effectiveRules, setEffectiveRules] = useState<
    { id: string; name: string; ruleType: RuleType; scopeType: string; severity: string; version: number; config: Record<string, number> }[]
  >([]);
  const [alarms, setAlarms] = useState<AlarmItem[]>([]);
  const [selectedGpuId, setSelectedGpuId] = useState<string>('');
  const [rangeMin, setRangeMin] = useState(30);
  const [history, setHistory] = useState<TelemetryHistoryResponse | null>(null);
  const [newToken, setNewToken] = useState<string | null>(null);
  const [maintReason, setMaintReason] = useState('计划内 GPU 驱动升级');
  const [maintHours, setMaintHours] = useState(2);
  const [error, setError] = useState<string | null>(null);
  const [credsError, setCredsError] = useState<string | null>(null);
  const [rulesError, setRulesError] = useState<string | null>(null);
  const [alarmsError, setAlarmsError] = useState<string | null>(null);
  const [loadingCore, setLoadingCore] = useState(false);
  const historyAbortRef = useRef<AbortController | null>(null);

  const loadCreds = useCallback(
    async (signal?: AbortSignal) => {
      if (!deviceId || !isAdmin) return;
      try {
        const res = await api.get<DeviceCredentialItem[]>(`/api/v1/devices/${deviceId}/credentials`, { signal });
        if (signal?.aborted) return;
        setCreds(res);
        setCredsError(null);
      } catch (err) {
        if (signal?.aborted || (err instanceof DOMException && err.name === 'AbortError')) return;
        setCredsError(err instanceof Error ? err.message : '采集失败');
      }
    },
    [deviceId, isAdmin],
  );

  const loadRules = useCallback(
    async (signal?: AbortSignal) => {
      if (!deviceId) return;
      try {
        const res = await api.get<typeof effectiveRules>(`/api/v1/devices/${deviceId}/effective-rules`, { signal });
        if (signal?.aborted) return;
        setEffectiveRules(res);
        setRulesError(null);
      } catch (err) {
        if (signal?.aborted || (err instanceof DOMException && err.name === 'AbortError')) return;
        setRulesError(err instanceof Error ? err.message : '采集失败');
      }
    },
    [deviceId],
  );

  const loadAlarms = useCallback(
    async (signal?: AbortSignal) => {
      if (!deviceId) return;
      try {
        const res = await api.get<PageResponse<AlarmItem>>(`/api/v1/alarms?deviceId=${deviceId}&page=1&size=20`, { signal });
        if (signal?.aborted) return;
        setAlarms(res.items);
        setAlarmsError(null);
      } catch (err) {
        if (signal?.aborted || (err instanceof DOMException && err.name === 'AbortError')) return;
        setAlarmsError(err instanceof Error ? err.message : '采集失败');
      }
    },
    [deviceId],
  );

  const loadCore = useCallback(
    async (signal?: AbortSignal) => {
      if (!deviceId) return;
      setLoadingCore(true);
      try {
        const [d, g] = await Promise.all([
          api.get<DeviceItem>(`/api/v1/devices/${deviceId}`, { signal }),
          api.get<GpuLatest[]>(`/api/v1/devices/${deviceId}/telemetry/latest`, { signal }),
        ]);
        if (signal?.aborted) return;
        setDevice(d);
        setGpus(g);
        setSelectedGpuId((prev) => prev || g[0]?.gpuId || '');
        setError(null);
      } catch (err) {
        if (signal?.aborted || (err instanceof DOMException && err.name === 'AbortError')) return;
        setError(err instanceof Error ? err.message : '加载设备详情失败');
      } finally {
        if (!signal?.aborted) setLoadingCore(false);
      }
    },
    [deviceId],
  );

  const loadHistory = useCallback(async () => {
    if (!deviceId) return;
    historyAbortRef.current?.abort();
    const ctrl = new AbortController();
    historyAbortRef.current = ctrl;
    const to = Date.now();
    const from = to - rangeMin * 60_000;
    const qs = new URLSearchParams({ from: String(from), to: String(to), maxPoints: '240' });
    if (selectedGpuId) qs.set('gpuId', selectedGpuId);
    try {
      const res = await api.get<TelemetryHistoryResponse>(`/api/v1/devices/${deviceId}/telemetry/history?${qs.toString()}`, {
        signal: ctrl.signal,
      });
      if (!ctrl.signal.aborted) setHistory(res);
    } catch (err) {
      if (ctrl.signal.aborted || (err instanceof DOMException && err.name === 'AbortError')) return;
      setError(err instanceof Error ? err.message : '加载历史曲线失败');
    }
  }, [deviceId, selectedGpuId, rangeMin]);

  useEffect(() => {
    if (!deviceId) {
      setDevice(null);
      setGpus([]);
      setCreds([]);
      setEffectiveRules([]);
      setAlarms([]);
      setHistory(null);
      setNewToken(null);
      setError(null);
      setCredsError(null);
      setRulesError(null);
      setAlarmsError(null);
      return;
    }

    const ctrl = new AbortController();
    setDevice(null);
    setGpus([]);
    setCreds([]);
    setEffectiveRules([]);
    setAlarms([]);
    setHistory(null);
    setNewToken(null);
    setSelectedGpuId('');
    setError(null);
    setCredsError(null);
    setRulesError(null);
    setAlarmsError(null);
    setTab((prev) => (prev === 'credentials' && !isAdmin ? 'latest' : prev));

    loadCore(ctrl.signal);
    if (isAdmin) loadCreds(ctrl.signal);
    loadRules(ctrl.signal);
    loadAlarms(ctrl.signal);

    const subId = `dev-${deviceId}`;
    streamWs.subscribe(subId, 'DEVICE_TELEMETRY', deviceId);
    const unsub = streamWs.onMessage((msg) => {
      if (msg.type === 'TELEMETRY_UPDATED' && msg.subscriptionId === subId && msg.data) {
        const d = msg.data as { gpus?: GpuLatest[]; healthStatus?: DeviceItem['healthStatus']; sampledAt?: number };
        if (d.gpus) {
          setGpus((prev) =>
            prev.map((card) => {
              const incoming = d.gpus!.find((u) => u.gpuId === card.gpuId);
              return incoming ? { ...card, ...incoming } : card;
            }),
          );
        }
      }
    });

    return () => {
      ctrl.abort();
      unsub();
      streamWs.unsubscribe(subId);
      historyAbortRef.current?.abort();
    };
  }, [deviceId, isAdmin, loadCore, loadCreds, loadRules, loadAlarms]);

  useEffect(() => {
    if (tab === 'history' && deviceId) {
      loadHistory();
    }
  }, [tab, deviceId, selectedGpuId, rangeMin, loadHistory]);

  useEffect(() => {
    if (!deviceId) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [deviceId, onClose]);

  const tempOption = useMemo(() => {
    const pts = [...(history?.points ?? [])].sort((a, b) => a.ts - b.ts);
    return {
      color: ['rgb(209,39,48)', '#305680', '#94a3b8'],
      tooltip: { trigger: 'axis', backgroundColor: '#fff', borderColor: '#e2e8f0', textStyle: { fontSize: 12 } },
      legend: { data: ['峰值 (Max)', '均值 (Avg)', '谷值 (Min)'], top: 0, right: 8, textStyle: { fontSize: 11 } },
      grid: { left: 16, right: 24, top: 34, bottom: 12, containLabel: true },
      xAxis: {
        type: 'category',
        data: pts.map((p) => formatTime(p.ts)),
        boundaryGap: false,
        axisLabel: { fontSize: 10, color: '#64748b', hideOverlap: true, alignMaxLabel: 'right', alignMinLabel: 'left' },
      },
      yAxis: {
        type: 'value',
        scale: true,
        min: (v: { min: number }) => Math.floor((v.min - 3) / 5) * 5,
        max: (v: { max: number }) => Math.ceil((v.max + 3) / 5) * 5,
        axisLabel: { fontSize: 10, color: '#64748b', formatter: '{value}°C' },
        splitLine: { lineStyle: { color: '#f1f5f9' } },
      },
      series: [
        { name: '峰值 (Max)', type: 'line', smooth: false, showSymbol: false, data: pts.map((p) => p.tempMax), itemStyle: { color: 'rgb(209,39,48)' }, lineStyle: { width: 2, color: 'rgb(209,39,48)' } },
        { name: '均值 (Avg)', type: 'line', smooth: false, showSymbol: false, data: pts.map((p) => p.tempAvg), itemStyle: { color: '#305680' }, lineStyle: { width: 1.8, color: '#305680' } },
        { name: '谷值 (Min)', type: 'line', smooth: false, showSymbol: false, data: pts.map((p) => p.tempMin), itemStyle: { color: '#94a3b8' }, lineStyle: { width: 1.2, type: 'dashed', color: '#94a3b8' } },
      ],
    };
  }, [history]);

  const slopeOption = useMemo(() => {
    const pts = [...(history?.points ?? [])].sort((a, b) => a.ts - b.ts);
    return {
      color: ['rgb(246,103,22)'],
      tooltip: { trigger: 'axis', backgroundColor: '#fff', borderColor: '#e2e8f0', textStyle: { fontSize: 12 } },
      grid: { left: 16, right: 24, top: 22, bottom: 12, containLabel: true },
      xAxis: {
        type: 'category',
        data: pts.map((p) => formatTime(p.ts)),
        boundaryGap: false,
        axisLabel: { fontSize: 10, color: '#64748b', hideOverlap: true, alignMaxLabel: 'right', alignMinLabel: 'left' },
      },
      yAxis: {
        type: 'value',
        scale: true,
        min: (v: { min: number }) => Number((v.min - 0.1).toFixed(2)),
        max: (v: { max: number }) => Number((v.max + 0.1).toFixed(2)),
        axisLabel: { fontSize: 10, color: '#64748b', formatter: '{value}/s' },
        splitLine: { lineStyle: { color: '#f1f5f9' } },
      },
      series: [
        {
          name: '最大斜率 (°C/s)',
          type: 'line',
          smooth: false,
          showSymbol: false,
          data: pts.map((p) => p.slopeMax),
          itemStyle: { color: 'rgb(246,103,22)' },
          lineStyle: { width: 2, color: 'rgb(246,103,22)' },
          areaStyle: { color: 'rgba(246,103,22,0.1)' },
        },
      ],
    };
  }, [history]);

  if (!deviceId) return null;

  const handleRotate = async () => {
    if (!window.confirm('轮换 Token 将立即吊销旧凭据，确定继续吗？')) return;
    setError(null);
    try {
      const res = await api.post<{ accessToken: string }>(`/api/v1/devices/${deviceId}/credentials/rotate`);
      setNewToken(res.accessToken);
      const updatedCreds = await api.get<DeviceCredentialItem[]>(`/api/v1/devices/${deviceId}/credentials`);
      setCreds(updatedCreds);
      onToast('已生成新 Token 并吊销旧凭据');
    } catch (err) {
      setError(err instanceof Error ? err.message : '轮换凭据失败');
    }
  };

  const handleRevoke = async () => {
    if (!window.confirm('吊销后该设备将无法继续上报遥测，确定继续吗？')) return;
    setError(null);
    try {
      await api.del(`/api/v1/devices/${deviceId}/credentials`);
      setNewToken(null);
      const updatedCreds = await api.get<DeviceCredentialItem[]>(`/api/v1/devices/${deviceId}/credentials`);
      setCreds(updatedCreds);
      onToast('已吊销该设备当前 Token');
    } catch (err) {
      setError(err instanceof Error ? err.message : '吊销凭据失败');
    }
  };

  const handleMaintenance = async (enabled: boolean) => {
    setError(null);
    try {
      const until = Date.now() + maintHours * 3600_000;
      await api.put(`/api/v1/devices/${deviceId}/maintenance`, {
        enabled,
        maintenanceUntil: enabled ? until : null,
        reason: maintReason,
        suppressCriticalNotify: false,
      });
      await loadCore();
      onChanged();
      onToast(enabled ? `已开启 ${maintHours} 小时维护期` : '已结束维护期');
    } catch (err) {
      setError(err instanceof Error ? err.message : '更新维护状态失败');
    }
  };

  const handleArchive = async () => {
    if (!window.confirm(`确定归档设备 ${device?.name} 吗？其历史遥测和告警将被保留。`)) return;
    setError(null);
    try {
      await api.del(`/api/v1/devices/${deviceId}`);
      onToast(`已归档设备 ${device?.name}`);
      onChanged();
      onClose();
    } catch (err) {
      setError(err instanceof Error ? err.message : '归档设备失败');
    }
  };

  const tabs: { id: TabId; label: string; icon: React.ReactNode }[] = [
    { id: 'latest', label: '最新遥测', icon: <Table2 className="w-4 h-4" /> },
    { id: 'history', label: '历史曲线', icon: <Activity className="w-4 h-4" /> },
    { id: 'alarms', label: `关联告警 (${alarmsError ? '--' : alarms.length})`, icon: <AlertTriangle className="w-4 h-4" /> },
    ...(isAdmin ? [{ id: 'credentials' as TabId, label: '访问凭据', icon: <KeyRound className="w-4 h-4" /> }] : []),
    { id: 'rules', label: '生效规则', icon: <SlidersHorizontal className="w-4 h-4" /> },
    { id: 'basic', label: '基本信息', icon: <Info className="w-4 h-4" /> },
  ];

  return (
    <div className="fixed inset-0 z-50 flex justify-end">
      <div className="flex-1 bg-black/30" onClick={onClose} aria-hidden="true" />
      <div
        role="dialog"
        aria-modal="true"
        aria-labelledby="device-drawer-title"
        className="w-full max-w-[740px] bg-white h-full shadow-2xl flex flex-col animate-slide-in-right"
      >
        <div className="bg-[#305680] text-white px-5 py-4 flex items-start justify-between shrink-0">
          <div className="min-w-0">
            <div className="flex items-center gap-2 flex-wrap">
              <h2 id="device-drawer-title" className="text-[18px] font-medium font-mono">
                {device?.name ?? (loadingCore ? '加载中...' : '设备详情')}
              </h2>
              {device && (
                <span className="text-[11px] px-2 py-0.5 rounded bg-white/15 whitespace-nowrap">
                  {device.connectivityStatus} / {device.healthStatus} / {device.monitoringStatus}
                </span>
              )}
            </div>
            {device && (
              <p className="text-[12px] text-[#a7c1de] mt-1 font-mono truncate">
                {device.rackCode ?? '未绑机柜'} · {device.gpuCount}× {device.gpuModel} · IP {device.ipAddress ?? '-'}
              </p>
            )}
          </div>
          <button onClick={onClose} aria-label="关闭设备详情" className="p-1.5 rounded-full hover:bg-white/15 shrink-0">
            <X className="w-5 h-5" />
          </button>
        </div>

        <div className="flex items-center border-b border-slate-200 px-2 bg-white shrink-0 overflow-x-auto">
          {tabs.map((t) => (
            <button
              key={t.id}
              onClick={() => setTab(t.id)}
              className={`flex items-center gap-1.5 px-3.5 py-3 text-[12.5px] font-medium border-b-2 whitespace-nowrap ${
                tab === t.id ? 'border-[#305680] text-[#305680]' : 'border-transparent text-slate-600 hover:text-slate-900'
              }`}
            >
              {t.icon} {t.label}
            </button>
          ))}
        </div>

        <div className="flex-1 overflow-y-auto tb-scroll p-5 bg-[#f5f6f8] space-y-4">
          {error && (
            <div role="alert" className="p-3 rounded bg-red-50 border border-red-200 text-red-700 text-[12px] flex items-center justify-between gap-2">
              <span>{error}</span>
              <button onClick={() => loadCore()} className="px-2 py-0.5 rounded border border-red-300 bg-white hover:bg-red-50 text-[11px]">
                重试
              </button>
            </div>
          )}

          {tab === 'latest' && (
            <div className="tb-card overflow-hidden">
              <div className="px-4 py-2.5 bg-slate-50 border-b border-slate-200 flex items-center justify-between text-[12px] text-slate-600">
                <span>按物理 GPU 卡实时展示</span>
                <span className="font-mono">{gpus.length} 张 GPU</span>
              </div>
              <div className="overflow-x-auto">
                <table className="w-full text-[12px] min-w-[560px]">
                  <thead className="bg-slate-50 border-b border-slate-200 text-slate-600 text-left whitespace-nowrap">
                    <tr>
                      <th className="px-3 py-2 font-medium">GPU 卡</th>
                      <th className="px-3 py-2 font-medium text-right">温度</th>
                      <th className="px-3 py-2 font-medium text-right">温升斜率</th>
                      <th className="px-3 py-2 font-medium text-right">功耗</th>
                      <th className="px-3 py-2 font-medium text-right">显存</th>
                      <th className="px-3 py-2 font-medium text-right">风扇</th>
                      <th className="px-3 py-2 font-medium">采样时间</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-slate-100 font-mono">
                    {gpus.length === 0 ? (
                      <tr>
                        <td colSpan={7} className="px-3 py-8 text-center text-slate-500 font-sans">
                          {loadingCore ? '正在加载 GPU 卡遥测...' : '暂无 GPU 卡遥测记录'}
                        </td>
                      </tr>
                    ) : (
                      gpus.map((g) => (
                        <tr
                          key={g.gpuId}
                          onClick={() => {
                            setSelectedGpuId(g.gpuId);
                            setTab('history');
                          }}
                          className="hover:bg-[#305680]/[0.05] cursor-pointer"
                        >
                          <td className="px-3 py-2.5">
                            <div className="font-medium text-[#305680]">GPU {g.gpuIndex}</div>
                            <div className="text-[10px] text-slate-500 truncate max-w-[140px]">{g.gpuUuid}</div>
                          </td>
                          <td
                            className={`px-3 py-2.5 text-right font-medium ${
                              g.temperatureC !== null && g.temperatureC >= 85 ? 'text-[rgb(209,39,48)]' : 'text-slate-800'
                            }`}
                          >
                            {g.temperatureC !== null && g.temperatureC !== undefined ? `${g.temperatureC.toFixed(1)}°C` : '--'}
                          </td>
                          <td
                            className={`px-3 py-2.5 text-right ${
                              g.slopeCPerSec !== null && g.slopeCPerSec >= 0.4 ? 'text-[rgb(246,103,22)] font-medium' : 'text-slate-600'
                            }`}
                          >
                            {g.slopeCPerSec !== null && g.slopeCPerSec !== undefined
                              ? `${g.slopeCPerSec >= 0 ? '+' : ''}${g.slopeCPerSec.toFixed(3)}/s`
                              : '--'}
                          </td>
                          <td className="px-3 py-2.5 text-right text-slate-700">
                            {g.powerW !== null && g.powerW !== undefined ? `${g.powerW} W` : '--'}
                          </td>
                          <td className="px-3 py-2.5 text-right text-slate-700">
                            {g.memoryUsedPct !== null && g.memoryUsedPct !== undefined ? `${g.memoryUsedPct.toFixed(1)}%` : '--'}
                          </td>
                          <td className="px-3 py-2.5 text-right text-slate-600">{g.fanRpm ?? '--'}</td>
                          <td className="px-3 py-2.5 text-slate-500 text-[11px] whitespace-nowrap">{formatRelative(g.sampledAt)}</td>
                        </tr>
                      ))
                    )}
                  </tbody>
                </table>
              </div>
            </div>
          )}

          {tab === 'history' && (
            <div className="space-y-4">
              <div className="tb-card p-3 flex flex-wrap items-center justify-between gap-2 text-[12px]">
                <select
                  value={selectedGpuId}
                  onChange={(e) => setSelectedGpuId(e.target.value)}
                  className="px-2.5 py-1.5 border border-slate-300 rounded bg-white font-mono"
                >
                  <option value="">整机所有 GPU 聚合</option>
                  {gpus.map((g) => (
                    <option key={g.gpuId} value={g.gpuId}>
                      GPU {g.gpuIndex} ({g.gpuUuid})
                    </option>
                  ))}
                </select>
                <div className="flex items-center gap-1 bg-slate-100 p-0.5 rounded">
                  {[5, 30, 60, 360, 1440].map((m) => (
                    <button
                      key={m}
                      onClick={() => setRangeMin(m)}
                      className={`px-2 py-1 rounded ${rangeMin === m ? 'bg-white text-[#305680] shadow-sm font-medium' : 'text-slate-600'}`}
                    >
                      {m >= 60 ? `${m / 60}h` : `${m}m`}
                    </button>
                  ))}
                </div>
              </div>
              <div className="tb-card p-3.5">
                <div className="flex justify-between items-center mb-1">
                  <span className="text-[13px] font-medium text-slate-800">温度曲线（MIN / AVG / MAX 聚合）</span>
                  <span className="text-[11px] font-mono text-slate-500">
                    桶粒度 {history ? `${Math.round(history.intervalMs / 1000)}s` : '--'}
                  </span>
                </div>
                {history && history.points.length === 0 ? (
                  <div className="h-[210px] flex items-center justify-center text-slate-400 text-[12px]">该时间窗暂无历史数据</div>
                ) : (
                  <EChartBox option={tempOption} height={210} />
                )}
              </div>
              <div className="tb-card p-3.5">
                <div className="text-[13px] font-medium text-slate-800 mb-1">温升斜率 ΔT/Δt (°C/s)</div>
                {history && history.points.length === 0 ? (
                  <div className="h-[180px] flex items-center justify-center text-slate-400 text-[12px]">该时间窗暂无斜率数据</div>
                ) : (
                  <EChartBox option={slopeOption} height={180} />
                )}
              </div>
            </div>
          )}

          {tab === 'alarms' && (
            <div className="space-y-2.5">
              {alarmsError ? (
                <div role="alert" className="tb-card p-6 text-center text-red-700 text-[13px] space-y-2 bg-red-50/40 border-red-200">
                  <div>采集失败：{alarmsError}</div>
                  <button
                    onClick={() => loadAlarms()}
                    className="px-3 py-1 rounded bg-white border border-red-300 hover:bg-red-50 text-[12px]"
                  >
                    重试
                  </button>
                </div>
              ) : alarms.length === 0 ? (
                <div className="tb-card p-8 text-center text-slate-500 text-[13px]">该设备暂无告警记录</div>
              ) : (
                alarms.map((a) => {
                  const sev = SEVERITY_META[a.severity];
                  const st = ALARM_STATUS_META[a.status];
                  return (
                    <button
                      key={a.id}
                      onClick={() => {
                        onClose();
                        onOpenAlarm(a.id);
                      }}
                      className="w-full text-left tb-card p-3.5 hover:shadow-md transition-shadow"
                    >
                      <div className="flex justify-between gap-2 text-[13px]">
                        <span className="font-medium text-slate-800">{a.title}</span>
                        <span className="text-[11px] text-slate-500 shrink-0 font-mono">{formatDateTime(a.startedAt)}</span>
                      </div>
                      <div className="mt-2 flex items-center gap-2 text-[11px] flex-wrap">
                        <span
                          className="px-1.5 py-0.5 rounded border font-medium whitespace-nowrap"
                          style={{ color: sev.color, backgroundColor: sev.bg, borderColor: sev.border }}
                        >
                          {sev.label}
                        </span>
                        <span className="px-1.5 py-0.5 rounded whitespace-nowrap" style={{ color: st.color, backgroundColor: st.bg }}>
                          {st.label}
                        </span>
                        <span className="text-slate-600 ml-auto font-mono">
                          触发 {a.occurrenceCount} 次 · 峰值{' '}
                          {a.peakTempC !== null && a.peakTempC !== undefined ? `${a.peakTempC}°C` : '--'}
                        </span>
                      </div>
                    </button>
                  );
                })
              )}
            </div>
          )}

          {tab === 'credentials' && isAdmin && (
            <div className="space-y-4">
              {newToken && (
                <div className="p-3.5 rounded bg-emerald-50 border border-emerald-200 space-y-2 text-[12px]">
                  <div className="font-medium text-emerald-800">新凭据已生成（仅展示一次，请立即保存）：</div>
                  <div className="flex items-center gap-2 font-mono bg-white border border-emerald-200 rounded p-2">
                    <span className="flex-1 break-all">{newToken}</span>
                    <button
                      onClick={() => {
                        navigator.clipboard?.writeText(newToken);
                        onToast('已复制 Token');
                      }}
                      className="px-2 py-1 rounded bg-[#305680] text-white text-[11px] inline-flex items-center gap-1 shrink-0"
                    >
                      <Copy className="w-3 h-3" /> 复制
                    </button>
                  </div>
                </div>
              )}

              <div className="flex gap-2">
                <button
                  onClick={handleRotate}
                  className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded bg-[#305680] hover:bg-[#527dad] text-white text-[12px] font-medium"
                >
                  <RotateCcw className="w-3.5 h-3.5" /> 轮换 Token
                </button>
                <button
                  onClick={handleRevoke}
                  className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded border border-red-300 text-red-700 hover:bg-red-50 text-[12px]"
                >
                  吊销当前 Token
                </button>
              </div>

              {credsError && (
                <div role="alert" className="p-3 rounded bg-red-50 border border-red-200 text-red-700 text-[12px] flex items-center justify-between gap-2">
                  <span>采集失败：{credsError}</span>
                  <button onClick={() => loadCreds()} className="px-2.5 py-0.5 rounded border border-red-300 bg-white hover:bg-red-50 text-[11px] shrink-0">
                    重试
                  </button>
                </div>
              )}

              <div className="tb-card overflow-hidden">
                <table className="w-full text-[12px]">
                  <thead className="bg-slate-50 border-b border-slate-200 text-left text-slate-600">
                    <tr>
                      <th className="px-3 py-2">Token 前缀</th>
                      <th className="px-3 py-2">状态</th>
                      <th className="px-3 py-2">创建时间</th>
                      <th className="px-3 py-2">最近使用</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-slate-100 font-mono">
                    {creds.length === 0 ? (
                      <tr>
                        <td colSpan={4} className="px-3 py-6 text-center text-slate-500 font-sans">
                          {credsError ? '凭据列表采集失败' : '暂无访问凭据'}
                        </td>
                      </tr>
                    ) : (
                      creds.map((c) => (
                        <tr key={c.id}>
                          <td className="px-3 py-2">{c.tokenPrefix}</td>
                          <td className="px-3 py-2">
                            <span
                              className={`px-1.5 py-0.5 rounded text-[11px] ${
                                c.status === 'ACTIVE' ? 'bg-emerald-50 text-emerald-700' : 'bg-slate-100 text-slate-500'
                              }`}
                            >
                              {c.status}
                            </span>
                          </td>
                          <td className="px-3 py-2 text-slate-500">{formatDateTime(c.createdAt)}</td>
                          <td className="px-3 py-2 text-slate-500">{formatDateTime(c.lastUsedAt)}</td>
                        </tr>
                      ))
                    )}
                  </tbody>
                </table>
              </div>

              <div className="tb-card p-3.5 text-[11px] text-slate-600 space-y-1.5">
                <div className="font-medium text-slate-700">HTTP 遥测接入示例：</div>
                <pre className="bg-slate-900 text-slate-100 p-2.5 rounded overflow-x-auto font-mono">
                  {`POST /api/v1/ingest/telemetry\nAuthorization: Bearer <YOUR_DEVICE_TOKEN>\nContent-Type: application/json`}
                </pre>
              </div>
            </div>
          )}

          {tab === 'rules' && (
            <div className="space-y-3">
              {rulesError ? (
                <div role="alert" className="tb-card p-6 text-center text-red-700 text-[13px] space-y-2 bg-red-50/40 border-red-200">
                  <div>采集失败：{rulesError}</div>
                  <button
                    onClick={() => loadRules()}
                    className="px-3 py-1 rounded bg-white border border-red-300 hover:bg-red-50 text-[12px]"
                  >
                    重试
                  </button>
                </div>
              ) : effectiveRules.length === 0 ? (
                <div className="tb-card p-8 text-center text-slate-500 text-[13px]">暂无匹配的生效规则</div>
              ) : (
                effectiveRules.map((r) => (
                  <div key={r.id} className="tb-card p-3.5 space-y-1.5 text-[12px]">
                    <div className="flex items-center justify-between gap-2">
                      <span className="font-medium text-slate-800">{r.name}</span>
                      <span className="px-2 py-0.5 rounded bg-slate-100 text-[#305680] font-mono text-[11px] whitespace-nowrap">
                        {r.scopeType} · v{r.version}
                      </span>
                    </div>
                    <div className="text-slate-600">
                      {RULE_TYPE_LABELS[r.ruleType]} · 级别 {r.severity}
                    </div>
                    <pre className="bg-slate-50 border border-slate-200 rounded p-2 font-mono text-[11px] overflow-x-auto">
                      {JSON.stringify(r.config, null, 2)}
                    </pre>
                  </div>
                ))
              )}
            </div>
          )}

          {tab === 'basic' && device && (
            <div className="space-y-4">
              <div className="tb-card divide-y divide-slate-100 text-[13px]">
                {[
                  ['设备 ID', device.id],
                  ['名称', device.name],
                  ['机柜 / U 位', `${device.rackCode ?? '未分配'} / ${device.unitRange ?? '-'}`],
                  ['GPU 配置', `${device.gpuCount}× ${device.gpuModel}`],
                  ['驱动版本', device.driverVersion ?? '-'],
                  ['管理 IP', device.ipAddress ?? '-'],
                  ['采样周期 / 离线超时', `${device.samplingIntervalSec}s / ${device.offlineTimeoutSec}s`],
                  ['最后接收 / 采样', `${formatDateTime(device.lastReceivedAt)} / ${formatDateTime(device.lastSampledAt)}`],
                ].map(([k, v]) => (
                  <div key={k} className="px-4 py-2.5 flex justify-between gap-4">
                    <span className="text-slate-500 shrink-0">{k}</span>
                    <span className="font-mono text-[12px] text-slate-800 text-right break-all">{v}</span>
                  </div>
                ))}
              </div>

              {isAdmin && (
                <div className="tb-card p-4 space-y-3 text-[13px]">
                  <div className="font-medium text-slate-800 inline-flex items-center gap-1.5">
                    <Wrench className="w-4 h-4 text-[#305680]" /> 维护期设置（抑制非严重通知）
                  </div>
                  <div className="grid grid-cols-3 gap-2">
                    <input
                      value={maintReason}
                      onChange={(e) => setMaintReason(e.target.value)}
                      className="col-span-2 px-3 py-1.5 border border-slate-300 rounded"
                      placeholder="维护原因"
                    />
                    <input
                      type="number"
                      min="1"
                      max="72"
                      value={maintHours}
                      onChange={(e) => setMaintHours(Number(e.target.value))}
                      className="px-3 py-1.5 border border-slate-300 rounded font-mono"
                    />
                  </div>
                  <div className="flex flex-wrap items-center gap-2">
                    <button onClick={() => handleMaintenance(true)} className="px-3 py-1.5 rounded bg-[#305680] hover:bg-[#527dad] text-white text-[12px]">
                      进入 {maintHours}h 维护期
                    </button>
                    {device.monitoringStatus === 'MAINTENANCE' && (
                      <button onClick={() => handleMaintenance(false)} className="px-3 py-1.5 rounded border border-slate-300 text-[12px]">
                        提前结束维护期
                      </button>
                    )}
                    <button
                      onClick={handleArchive}
                      className="ml-auto inline-flex items-center gap-1 px-3 py-1.5 rounded border border-red-300 text-red-700 hover:bg-red-50 text-[12px]"
                    >
                      <Trash2 className="w-3.5 h-3.5" /> 归档设备
                    </button>
                  </div>
                </div>
              )}
            </div>
          )}
        </div>
      </div>
    </div>
  );
};
