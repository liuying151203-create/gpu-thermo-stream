import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  AlertTriangle,
  ArrowRight,
  CheckCircle2,
  Flame,
  RefreshCw,
  Server,
  Thermometer,
  WifiOff,
  Zap,
} from 'lucide-react';
import { api, formatRelative, formatTime } from '../api/client';
import {
  ALARM_STATUS_META,
  AlarmItem,
  COOLING_LABELS,
  DashboardSummary,
  DashboardTrends,
  PageResponse,
  RackHealthItem,
  SEVERITY_META,
} from '../types/index';
import { EChartBox } from '../components/EChartBox';

interface DashboardPageProps {
  onDrillDevices: (filter: { connectivityStatus?: string; rackId?: string }) => void;
  onDrillAlarms: (filter: { severity?: string; status?: string }) => void;
  onOpenDevice: (deviceId: string) => void;
  onOpenAlarm: (alarmId: string) => void;
  refreshSignal: number;
}

const WINDOWS = [
  { label: '5m', minutes: 5 },
  { label: '30m', minutes: 30 },
  { label: '1h', minutes: 60 },
  { label: '6h', minutes: 360 },
  { label: '24h', minutes: 1440 },
];

export const DashboardPage: React.FC<DashboardPageProps> = ({
  onDrillDevices,
  onDrillAlarms,
  onOpenDevice,
  onOpenAlarm,
  refreshSignal,
}) => {
  const [minutes, setMinutes] = useState(30);
  const [summary, setSummary] = useState<DashboardSummary | null>(null);
  const [trends, setTrends] = useState<DashboardTrends | null>(null);
  const [racks, setRacks] = useState<RackHealthItem[]>([]);
  const [activeAlarms, setActiveAlarms] = useState<AlarmItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [initialLoaded, setInitialLoaded] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const loadAll = useCallback(
    async (signal?: AbortSignal) => {
      setLoading(true);
      try {
        const [s, t, r, a] = await Promise.all([
          api.get<DashboardSummary>('/api/v1/dashboard/summary', { signal }),
          api.get<DashboardTrends>(`/api/v1/dashboard/trends?minutes=${minutes}`, { signal }),
          api.get<RackHealthItem[]>('/api/v1/dashboard/rack-health', { signal }),
          api.get<PageResponse<AlarmItem>>('/api/v1/alarms?activeOnly=true&page=1&size=8', { signal }),
        ]);
        if (signal?.aborted) return;
        setSummary(s);
        setTrends(t);
        setRacks(r);
        setActiveAlarms(a.items);
        setError(null);
        setInitialLoaded(true);
      } catch (err) {
        if (signal?.aborted || (err instanceof DOMException && err.name === 'AbortError')) return;
        setError(err instanceof Error ? err.message : '采集失败');
      } finally {
        if (!signal?.aborted) setLoading(false);
      }
    },
    [minutes],
  );

  useEffect(() => {
    const ctrl = new AbortController();
    loadAll(ctrl.signal);
    const timer = window.setInterval(() => loadAll(ctrl.signal), 5000);
    return () => {
      ctrl.abort();
      window.clearInterval(timer);
    };
  }, [loadAll, refreshSignal]);

  const trendOption = useMemo(() => {
    const pts = [...(trends?.points ?? [])].sort((a, b) => a.ts - b.ts);
    return {
      color: ['rgb(209,39,48)', '#305680'],
      tooltip: {
        trigger: 'axis',
        backgroundColor: '#fff',
        borderColor: '#e2e8f0',
        textStyle: { color: '#1e293b', fontSize: 12 },
      },
      legend: {
        data: ['区间最高 GPU 温度 (°C)', '区间平均 GPU 温度 (°C)'],
        top: 0,
        right: 8,
        textStyle: { color: '#475569', fontSize: 12 },
      },
      grid: { left: 16, right: 24, top: 36, bottom: 14, containLabel: true },
      xAxis: {
        type: 'category',
        data: pts.map((p) => formatTime(p.ts)),
        boundaryGap: false,
        axisLine: { lineStyle: { color: '#cbd5e1' } },
        axisLabel: { color: '#64748b', fontSize: 11, hideOverlap: true, alignMaxLabel: 'right', alignMinLabel: 'left' },
      },
      yAxis: {
        type: 'value',
        scale: true,
        splitNumber: 4,
        min: (v: { min: number }) => Math.floor((Math.min(v.min, 85) - 5) / 5) * 5,
        max: (v: { max: number }) => Math.ceil((Math.max(v.max, 85) + 5) / 5) * 5,
        axisLabel: { color: '#64748b', fontSize: 11, formatter: '{value}°C' },
        splitLine: { lineStyle: { color: '#f1f5f9' } },
      },
      series: [
        {
          name: '区间最高 GPU 温度 (°C)',
          type: 'line',
          smooth: false,
          showSymbol: false,
          data: pts.map((p) => p.maxTempC),
          lineStyle: { width: 2.2, color: 'rgb(209, 39, 48)' },
          itemStyle: { color: 'rgb(209, 39, 48)' },
          areaStyle: { color: 'rgba(209, 39, 48, 0.08)' },
          markLine: {
            silent: true,
            symbol: 'none',
            animation: false,
            lineStyle: { color: 'rgb(209, 39, 48)', type: 'dashed', width: 1.4 },
            label: {
              formatter: '85°C 参考线',
              color: 'rgb(209, 39, 48)',
              fontSize: 10,
              position: 'insideStartTop',
              backgroundColor: 'rgba(255,255,255,0.9)',
              padding: [1, 5],
            },
            data: [{ yAxis: 85 }],
          },
        },
        {
          name: '区间平均 GPU 温度 (°C)',
          type: 'line',
          smooth: false,
          showSymbol: false,
          data: pts.map((p) => p.avgTempC),
          lineStyle: { width: 2, color: '#305680' },
          itemStyle: { color: '#305680' },
          areaStyle: { color: 'rgba(48, 86, 128, 0.09)' },
        },
      ],
    };
  }, [trends]);

  return (
    <div className="space-y-4 animate-fade-in">
      <div className="flex items-center justify-between flex-wrap gap-2">
        <div className="text-[12px] text-slate-600">
          实时快照指标（固定展示当前集群状态，不受下方趋势时间窗影响）
        </div>
        <button
          onClick={() => loadAll()}
          className="inline-flex items-center gap-1.5 px-2.5 py-1 rounded bg-white border border-slate-300 hover:bg-slate-50 text-[12px] text-slate-700"
        >
          <RefreshCw className={`w-3.5 h-3.5 ${loading ? 'animate-spin' : ''}`} />
          刷新
        </button>
      </div>

      {error && (
        <div
          role="alert"
          className="p-3 rounded bg-red-50 border border-red-200 text-red-700 text-[13px] flex items-center justify-between gap-2"
        >
          <span>采集失败：{error}</span>
          <button
            onClick={() => loadAll()}
            className="px-2.5 py-1 rounded bg-white border border-red-300 hover:bg-red-50 text-[12px] shrink-0"
          >
            重试
          </button>
        </div>
      )}

      <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-6 gap-3">
        <button
          onClick={() => onDrillDevices({})}
          className="tb-card p-3.5 text-left hover:border-[#527dad] hover:shadow-md transition-all"
        >
          <div className="flex items-center justify-between text-[12px] text-slate-600">
            <span>服务器总数 / 在线</span>
            <span className="p-1 rounded bg-[#305680]/10 text-[#305680]">
              <Server className="w-3.5 h-3.5" />
            </span>
          </div>
          <div className="mt-2 font-mono text-[24px] font-medium text-slate-900 leading-none">
            {summary ? summary.onlineDevices : '--'}
            <span className="text-[13px] text-slate-500"> / {summary ? summary.totalDevices : '--'}</span>
          </div>
          <div className="mt-1.5 text-[11px] text-slate-600">维护中：{summary ? summary.maintenanceDevices : '--'} 台</div>
        </button>

        <button
          onClick={() => onDrillDevices({ connectivityStatus: 'OFFLINE' })}
          className="tb-card p-3.5 text-left hover:border-[#527dad] hover:shadow-md transition-all"
        >
          <div className="flex items-center justify-between text-[12px] text-slate-600">
            <span>当前离线设备</span>
            <span className="p-1 rounded bg-slate-100 text-slate-600">
              <WifiOff className="w-3.5 h-3.5" />
            </span>
          </div>
          <div className="mt-2 font-mono text-[24px] font-medium text-slate-800 leading-none">
            {summary ? summary.offlineDevices : '--'}
          </div>
          <div className="mt-1.5 text-[11px] text-[#305680]">点击下钻离线列表 →</div>
        </button>

        <button
          onClick={() => onDrillAlarms({ severity: 'CRITICAL', status: 'ACTIVE' })}
          className="tb-card p-3.5 text-left hover:border-[#527dad] hover:shadow-md transition-all"
        >
          <div className="flex items-center justify-between text-[12px] text-slate-600">
            <span>严重活跃告警</span>
            <span className="p-1 rounded bg-[rgba(209,39,48,0.1)] text-[rgb(209,39,48)]">
              <Flame className="w-3.5 h-3.5" />
            </span>
          </div>
          <div className="mt-2 font-mono text-[24px] font-medium text-[rgb(209,39,48)] leading-none">
            {summary ? summary.criticalAlarms : '--'}
          </div>
          <div className="mt-1.5 text-[11px] text-[#305680]">点击下钻严重告警 →</div>
        </button>

        <button
          onClick={() => onDrillAlarms({ status: 'ACTIVE' })}
          className="tb-card p-3.5 text-left hover:border-[#527dad] hover:shadow-md transition-all"
        >
          <div className="flex items-center justify-between text-[12px] text-slate-600">
            <span>活跃告警 / 未认领</span>
            <span className="p-1 rounded bg-[rgba(246,103,22,0.1)] text-[rgb(246,103,22)]">
              <AlertTriangle className="w-3.5 h-3.5" />
            </span>
          </div>
          <div className="mt-2 font-mono text-[24px] font-medium text-slate-900 leading-none">
            {summary ? summary.activeAlarms : '--'}
            <span className="text-[13px] text-[rgb(246,103,22)]"> ({summary ? summary.unclaimedAlarms : '--'} 待领)</span>
          </div>
          <div className="mt-1.5 text-[11px] text-slate-600">温升预警：{summary ? summary.slopeWarnings : '--'} 条</div>
        </button>

        <div className="tb-card p-3.5">
          <div className="flex items-center justify-between text-[12px] text-slate-600">
            <span>当前最高 / 平均卡温</span>
            <span className="p-1 rounded bg-amber-50 text-amber-700">
              <Thermometer className="w-3.5 h-3.5" />
            </span>
          </div>
          <div className="mt-2 font-mono text-[24px] font-medium text-slate-900 leading-none">
            {summary?.maxTempC !== null && summary?.maxTempC !== undefined ? `${summary.maxTempC}°C` : '--'}
          </div>
          <div className="mt-1.5 text-[11px] text-slate-600">
            平均：{summary?.avgTempC !== null && summary?.avgTempC !== undefined ? `${summary.avgTempC}°C` : '--'}
          </div>
        </div>

        <div className="tb-card p-3.5">
          <div className="flex items-center justify-between text-[12px] text-slate-600">
            <span>在线 GPU 合计功耗</span>
            <span className="p-1 rounded bg-emerald-50 text-emerald-700">
              <Zap className="w-3.5 h-3.5" />
            </span>
          </div>
          <div className="mt-2 font-mono text-[24px] font-medium text-slate-900 leading-none">
            {summary &&
            summary.totalGpuPowerW !== null &&
            summary.totalGpuPowerW !== undefined &&
            summary.reportingGpus > 0
              ? `${(summary.totalGpuPowerW / 1000).toFixed(1)}`
              : '--'}
            <span className="text-[13px] text-slate-500"> kW</span>
          </div>
          <div className="mt-1.5 text-[11px] text-slate-600">
            上报卡数：{summary ? summary.reportingGpus : '--'} 张（非整柜电力）
          </div>
        </div>
      </div>

      {/* Historical Trend Chart + Active Alarm Feed */}
      <div className="grid grid-cols-1 xl:grid-cols-12 gap-4">
        <div className="tb-card p-4 xl:col-span-8 flex flex-col">
          <div className="flex flex-wrap items-center justify-between gap-2 mb-2">
            <div>
              <h2 className="text-[15px] font-medium text-slate-800">集群温度趋势（区间聚合）</h2>
              <p className="text-[11px] text-slate-500">
                仅此趋势图随时间窗变化 · 聚合粒度 {trends?.intervalSec ?? '--'}s（保留区间峰值）
              </p>
            </div>
            <div className="flex items-center gap-1 bg-slate-100 p-0.5 rounded">
              {WINDOWS.map((w) => (
                <button
                  key={w.minutes}
                  onClick={() => setMinutes(w.minutes)}
                  className={`px-2.5 py-1 rounded text-[11px] font-medium transition-colors ${
                    minutes === w.minutes ? 'bg-white text-[#305680] shadow-sm' : 'text-slate-600 hover:text-slate-900'
                  }`}
                >
                  {w.label}
                </button>
              ))}
            </div>
          </div>

          {error && !trends ? (
            <div className="h-[260px] flex flex-col items-center justify-center text-red-700 text-[13px] border border-dashed border-red-200 rounded bg-red-50/40 gap-2">
              <span>采集失败，无法加载趋势数据</span>
              <button onClick={() => loadAll()} className="px-3 py-1 rounded border border-red-300 bg-white text-[12px]">
                重试
              </button>
            </div>
          ) : !initialLoaded && loading ? (
            <div className="h-[260px] flex items-center justify-center text-slate-500 text-[13px]">正在加载趋势数据...</div>
          ) : trends && trends.points.length === 0 ? (
            <div className="h-[260px] flex flex-col items-center justify-center text-slate-500 text-[13px] border border-dashed border-slate-200 rounded px-4 text-center">
              当前时间窗内暂无历史遥测数据
              <span className="text-[11px] text-slate-400 mt-1">请在「GPU 设备」完成设备注册并接入遥测上报</span>
            </div>
          ) : (
            <EChartBox option={trendOption} height={260} />
          )}
        </div>

        <div className="tb-card p-4 xl:col-span-4 flex flex-col">
          <div className="flex items-center justify-between mb-3">
            <h2 className="text-[15px] font-medium text-slate-800 flex items-center gap-1.5">
              <AlertTriangle className="w-4 h-4 text-[rgb(246,103,22)]" />
              活跃告警
            </h2>
            <button
              onClick={() => onDrillAlarms({ status: 'ACTIVE' })}
              className="text-[12px] text-[#305680] hover:underline inline-flex items-center gap-1"
            >
              全部告警 <ArrowRight className="w-3.5 h-3.5" />
            </button>
          </div>
          <div className="space-y-2 overflow-y-auto tb-scroll max-h-[260px] pr-1 flex-1">
            {error ? (
              <div className="h-48 flex flex-col items-center justify-center text-red-700 text-[13px] gap-2">
                <span>采集失败</span>
                <button
                  onClick={() => loadAll()}
                  className="px-2.5 py-1 rounded border border-red-300 bg-white hover:bg-red-50 text-[12px]"
                >
                  重试
                </button>
              </div>
            ) : !initialLoaded && loading ? (
              <div className="h-48 flex items-center justify-center text-slate-500 text-[13px]">正在加载活跃告警...</div>
            ) : activeAlarms.length === 0 ? (
              <div className="h-48 flex flex-col items-center justify-center text-slate-500 text-[13px]">
                <CheckCircle2 className="w-7 h-7 text-emerald-600 mb-2" />
                当前无活跃告警
              </div>
            ) : (
              activeAlarms.map((a) => {
                const sev = SEVERITY_META[a.severity];
                const st = ALARM_STATUS_META[a.status];
                return (
                  <button
                    key={a.id}
                    onClick={() => onOpenAlarm(a.id)}
                    className="w-full text-left p-2.5 rounded border hover:shadow-sm transition-all"
                    style={{ backgroundColor: sev.bg, borderColor: sev.border }}
                  >
                    <div className="flex items-center justify-between gap-2">
                      <span className="text-[12px] font-mono font-medium text-slate-800 truncate">
                        {a.deviceName} {a.gpuLabel ? `· ${a.gpuLabel}` : ''}
                      </span>
                      <span className="text-[10px] text-slate-600 shrink-0">{formatRelative(a.lastTriggeredAt)}</span>
                    </div>
                    <p className="text-[12px] text-slate-700 mt-1 line-clamp-1">{a.title}</p>
                    <div className="mt-1.5 flex items-center justify-between text-[10px] gap-2">
                      <span className="px-1.5 py-0.5 rounded bg-white/85 font-medium whitespace-nowrap" style={{ color: st.color }}>
                        {st.label}
                      </span>
                      <span className="text-slate-600 truncate">{a.assigneeName ? `负责人：${a.assigneeName}` : '待认领'}</span>
                    </div>
                  </button>
                );
              })
            )}
          </div>
        </div>
      </div>

      {/* Rack Health Matrix */}
      <div className="tb-card p-4">
        <div className="flex items-center justify-between mb-3">
          <div>
            <h2 className="text-[15px] font-medium text-slate-800">机柜健康度矩阵</h2>
            <p className="text-[11px] text-slate-500">点击机柜标题进入该机柜设备列表，点击服务器节点打开详情抽屉</p>
          </div>
        </div>
        {error && racks.length === 0 ? (
          <div className="py-8 text-center text-red-700 text-[13px]">采集失败，未能加载机柜矩阵</div>
        ) : !initialLoaded && loading ? (
          <div className="py-8 text-center text-slate-500 text-[13px]">正在加载机柜矩阵...</div>
        ) : racks.length === 0 ? (
          <div className="py-8 text-center text-slate-500 text-[13px]">暂无机柜数据</div>
        ) : (
          <div className="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-4 gap-3">
            {racks.map((rack) => (
              <div key={rack.id} className="border border-slate-200 rounded bg-slate-50/70 p-3">
                <div className="flex items-center justify-between mb-2 gap-2">
                  <button
                    onClick={() => onDrillDevices({ rackId: rack.id })}
                    className="text-[13px] font-medium text-[#305680] hover:underline font-mono truncate"
                  >
                    {rack.code} · {rack.room}
                  </button>
                  <span className="text-[10px] px-1.5 py-0.5 rounded bg-white border border-slate-200 text-slate-600 whitespace-nowrap">
                    {COOLING_LABELS[rack.coolingType] ?? rack.coolingType} · {rack.ratedPowerKw}kW
                  </span>
                </div>
                {rack.devices.length === 0 ? (
                  <div className="py-5 text-center text-[11px] text-slate-500">暂无绑定设备</div>
                ) : (
                  <div className="grid grid-cols-2 gap-1.5">
                    {rack.devices.map((d) => {
                      const cls =
                        d.connectivityStatus === 'OFFLINE'
                          ? 'bg-slate-200/70 border-slate-300 text-slate-600'
                          : d.connectivityStatus === 'UNKNOWN'
                          ? 'bg-slate-50 border-slate-200 text-slate-600'
                          : d.healthStatus === 'CRITICAL'
                          ? 'bg-[rgba(209,39,48,0.1)] border-[rgb(209,39,48)]/50'
                          : d.healthStatus === 'WARNING'
                          ? 'bg-[rgba(246,103,22,0.1)] border-[rgb(246,103,22)]/50'
                          : 'bg-white border-emerald-500/40';
                      const statusLabel =
                        d.connectivityStatus === 'OFFLINE'
                          ? '离线'
                          : d.connectivityStatus === 'UNKNOWN'
                          ? '未上报'
                          : d.monitoringStatus === 'MAINTENANCE'
                          ? '维护'
                          : '在线';
                      return (
                        <button
                          key={d.id}
                          onClick={() => onOpenDevice(d.id)}
                          className={`text-left p-2 rounded border hover:shadow-sm transition-all ${cls}`}
                        >
                          <div className="text-[11px] font-mono font-medium text-slate-800 truncate">{d.name}</div>
                          <div className="mt-1 flex items-baseline justify-between font-mono text-[11px]">
                            <span>{d.maxTempC !== null && d.maxTempC !== undefined ? `${d.maxTempC}°C` : '--'}</span>
                            <span className="text-[10px] text-slate-600">{statusLabel}</span>
                          </div>
                        </button>
                      );
                    })}
                  </div>
                )}
              </div>
            ))}
          </div>
        )}
      </div>
    </div>
  );
};
