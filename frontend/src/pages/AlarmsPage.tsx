import React, { useCallback, useEffect, useState } from 'react';
import { Bell, CheckCircle2, ChevronLeft, ChevronRight, Download, RefreshCw, Search, UserCheck } from 'lucide-react';
import { api, formatDateTime, formatDuration } from '../api/client';
import { useAuth } from '../context/AuthContext';
import {
  ALARM_STATUS_META,
  AlarmItem,
  PageResponse,
  RULE_TYPE_LABELS,
  SEVERITY_META,
} from '../types/index';

interface AlarmsPageProps {
  initialSeverity?: string;
  initialStatus?: string;
  refreshSignal: number;
  onOpenAlarm: (alarmId: string) => void;
  onOpenDevice: (deviceId: string) => void;
  onToast: (msg: string) => void;
}

export const AlarmsPage: React.FC<AlarmsPageProps> = ({
  initialSeverity,
  initialStatus,
  refreshSignal,
  onOpenAlarm,
  onOpenDevice,
  onToast,
}) => {
  const { canOperate } = useAuth();
  const [data, setData] = useState<PageResponse<AlarmItem>>({ items: [], total: 0, page: 1, size: 15 });
  const [q, setQ] = useState('');
  const [severity, setSeverity] = useState(initialSeverity ?? '');
  const [status, setStatus] = useState(initialStatus ?? '');
  const [page, setPage] = useState(1);
  const [selected, setSelected] = useState<Map<string, number>>(new Map());
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(
    async (signal?: AbortSignal) => {
      setLoading(true);
      const qs = new URLSearchParams({ page: String(page), size: '15' });
      if (q.trim()) qs.set('q', q.trim());
      if (severity) qs.set('severity', severity);
      if (status) qs.set('status', status);
      try {
        const res = await api.get<PageResponse<AlarmItem>>(`/api/v1/alarms?${qs.toString()}`, { signal });
        if (signal?.aborted) return;
        setData(res);
        setError(null);
      } catch (err) {
        if (signal?.aborted || (err instanceof DOMException && err.name === 'AbortError')) return;
        setError(err instanceof Error ? err.message : '采集失败');
      } finally {
        if (!signal?.aborted) setLoading(false);
      }
    },
    [page, q, severity, status],
  );

  useEffect(() => {
    const ctrl = new AbortController();
    load(ctrl.signal);
    return () => ctrl.abort();
  }, [load, refreshSignal]);

  // Keep page-scoped selection strictly synced to current page items
  useEffect(() => {
    const currentById = new Map(data.items.map((a) => [a.id, a.actionVersion]));
    setSelected((prev) => {
      if (prev.size === 0) return prev;
      const next = new Map<string, number>();
      let changed = false;
      for (const [id, ver] of prev.entries()) {
        const latestVer = currentById.get(id);
        if (latestVer !== undefined) {
          next.set(id, latestVer);
          if (latestVer !== ver) changed = true;
        } else {
          changed = true;
        }
      }
      return changed ? next : prev;
    });
  }, [data.items]);

  const handleBatch = async (action: 'CLAIM' | 'ACK' | 'CLEAR') => {
    if (selected.size === 0) return;
    const items = Array.from(selected.entries()).map(([id, expectedVersion]) => ({ id, expectedVersion }));
    try {
      const res = await api.post<{ total: number; succeeded: number; failed: number }>('/api/v1/alarms/batch-actions', {
        action,
        items,
      });
      onToast(`批量${action === 'CLAIM' ? '认领' : action === 'ACK' ? '确认' : '清除'}：成功 ${res.succeeded}，失败 ${res.failed}`);
      setSelected(new Map());
      load();
    } catch (err) {
      onToast(err instanceof Error ? err.message : '批量操作失败');
    }
  };

  const handleExport = () => {
    const qs = new URLSearchParams();
    if (q.trim()) qs.set('q', q.trim());
    if (severity) qs.set('severity', severity);
    if (status) qs.set('status', status);
    window.open(`/api/v1/alarms/export?${qs.toString()}`, '_blank');
  };

  const allPageSelected = data.items.length > 0 && data.items.every((a) => selected.has(a.id));

  const toggleAll = () => {
    if (allPageSelected) {
      setSelected(new Map());
    } else {
      const next = new Map<string, number>();
      data.items.forEach((a) => next.set(a.id, a.actionVersion));
      setSelected(next);
    }
  };

  const totalPages = Math.max(1, Math.ceil(data.total / data.size));

  return (
    <div className="tb-card overflow-hidden animate-fade-in">
      <div className="p-4 border-b border-slate-200 flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-2.5 flex-wrap">
          <Bell className="w-5 h-5 text-[#305680]" />
          <h2 className="text-[16px] font-medium text-slate-800">告警中心</h2>
          <span className="text-[12px] text-slate-600 bg-slate-100 px-2 py-0.5 rounded font-mono">共 {data.total} 条</span>

          {canOperate && selected.size > 0 && (
            <div className="flex items-center gap-1.5 ml-2 pl-2 border-l border-slate-200 text-[12px]">
              <span className="text-slate-600">已选 {selected.size}：</span>
              <button onClick={() => handleBatch('CLAIM')} className="px-2 py-1 rounded bg-[#305680] text-white">批量认领</button>
              <button onClick={() => handleBatch('ACK')} className="px-2 py-1 rounded border border-[#305680] text-[#305680]">批量确认</button>
              <button onClick={() => handleBatch('CLEAR')} className="px-2 py-1 rounded border border-emerald-600 text-emerald-700">批量清除</button>
            </div>
          )}
        </div>

        <div className="flex flex-wrap items-center gap-2">
          <div className="relative">
            <Search className="w-4 h-4 text-slate-400 absolute left-2.5 top-1/2 -translate-y-1/2" />
            <input
              value={q}
              onChange={(e) => {
                setQ(e.target.value);
                setPage(1);
              }}
              placeholder="搜索设备 / 标题 / 处理人..."
              className="pl-8 pr-3 py-1.5 text-[13px] border border-slate-300 rounded w-48 focus:outline-none focus:border-[#305680]"
            />
          </div>
          <select
            value={severity}
            onChange={(e) => {
              setSeverity(e.target.value);
              setPage(1);
            }}
            className="px-2.5 py-1.5 text-[13px] border border-slate-300 rounded bg-white"
          >
            <option value="">全部级别</option>
            <option value="CRITICAL">严重</option>
            <option value="MAJOR">主要</option>
            <option value="MINOR">次要</option>
            <option value="WARNING">预警</option>
          </select>
          <select
            value={status}
            onChange={(e) => {
              setStatus(e.target.value);
              setPage(1);
            }}
            className="px-2.5 py-1.5 text-[13px] border border-slate-300 rounded bg-white"
          >
            <option value="">全部状态</option>
            <option value="ACTIVE">活动中</option>
            <option value="ACTIVE_UNACK">活动中 · 未确认</option>
            <option value="ACTIVE_ACK">活动中 · 已确认</option>
            <option value="CLEARED">已清除</option>
          </select>
          <button
            onClick={() => load()}
            className="p-1.5 rounded border border-slate-300 hover:bg-slate-50 text-slate-600"
            title="刷新"
            aria-label="刷新告警列表"
          >
            <RefreshCw className={`w-4 h-4 ${loading ? 'animate-spin' : ''}`} />
          </button>
          <button onClick={handleExport} className="inline-flex items-center gap-1 px-2.5 py-1.5 rounded border border-slate-300 hover:bg-slate-50 text-[12px] text-slate-700">
            <Download className="w-3.5 h-3.5" /> 导出 CSV
          </button>
        </div>
      </div>

      {error && (
        <div
          role="alert"
          className="mx-4 mt-3 p-3 rounded bg-red-50 border border-red-200 text-red-700 text-[12px] flex items-center justify-between"
        >
          <span>采集失败：{error}</span>
          <button onClick={() => load()} className="px-2.5 py-0.5 rounded bg-white border border-red-300">
            重试
          </button>
        </div>
      )}

      <div className="overflow-x-auto">
        <table className="w-full text-[13px] min-w-[1040px]">
          <thead className="bg-slate-50 border-b border-slate-200 text-slate-600 text-left text-[12px] whitespace-nowrap">
            <tr>
              {canOperate && (
                <th className="px-4 py-3 w-10">
                  <input type="checkbox" aria-label="全选当前页告警" checked={allPageSelected} onChange={toggleAll} />
                </th>
              )}
              <th className="px-4 py-3 font-medium">开始时间 / 持续</th>
              <th className="px-4 py-3 font-medium">设备 / GPU</th>
              <th className="px-4 py-3 font-medium">告警标题 / 规则类型</th>
              <th className="px-4 py-3 font-medium">级别</th>
              <th className="px-4 py-3 font-medium">状态</th>
              <th className="px-4 py-3 font-medium text-right">触发 / 峰值</th>
              <th className="px-4 py-3 font-medium text-center">触发次数</th>
              <th className="px-4 py-3 font-medium text-center">提前预警</th>
              <th className="px-4 py-3 font-medium">负责人</th>
            </tr>
          </thead>
          <tbody className="divide-y divide-slate-100">
            {data.items.length === 0 ? (
              <tr>
                <td colSpan={canOperate ? 10 : 9} className="px-4 py-12 text-center text-slate-500">
                  {error ? '告警列表采集失败，请点击重试' : loading ? '正在加载告警记录...' : '暂无符合条件的告警记录'}
                </td>
              </tr>
            ) : (
              data.items.map((a) => {
                const sev = SEVERITY_META[a.severity];
                const st = ALARM_STATUS_META[a.status];
                const displayTemp = a.currentTemp ?? a.triggerTempC;
                const tempDisplay =
                  displayTemp !== null && displayTemp !== undefined ? `${displayTemp}°C` : '--';
                const peakDisplay =
                  a.peakTempC !== null && a.peakTempC !== undefined ? `${a.peakTempC}°C` : '--';

                return (
                  <tr key={a.id} onClick={() => onOpenAlarm(a.id)} className="hover:bg-[#305680]/[0.04] cursor-pointer">
                    {canOperate && (
                      <td className="px-4 py-3" onClick={(e) => e.stopPropagation()}>
                        <input
                          type="checkbox"
                          aria-label={`选择告警 ${a.title}`}
                          checked={selected.has(a.id)}
                          onChange={() => {
                            const next = new Map(selected);
                            if (next.has(a.id)) next.delete(a.id);
                            else next.set(a.id, a.actionVersion);
                            setSelected(next);
                          }}
                        />
                      </td>
                    )}
                    <td className="px-4 py-3 whitespace-nowrap font-mono text-[11px]">
                      <div className="text-slate-700">{formatDateTime(a.startedAt)}</div>
                      <div className="text-slate-500">持续 {formatDuration(a.startedAt, a.clearedAt ?? Date.now())}</div>
                    </td>
                    <td className="px-4 py-3 whitespace-nowrap">
                      <button
                        onClick={(e) => {
                          e.stopPropagation();
                          onOpenDevice(a.deviceId);
                        }}
                        className="font-mono font-medium text-[#305680] hover:underline"
                      >
                        {a.deviceName}
                      </button>
                      <div className="text-[11px] text-slate-500">
                        {a.rackCode ?? '-'} {a.gpuLabel ? `· ${a.gpuLabel}` : ''}
                      </div>
                    </td>
                    <td className="px-4 py-3 max-w-[260px]">
                      <div className="font-medium text-slate-800 truncate">{a.title}</div>
                      <div className="text-[11px] text-slate-500">
                        {RULE_TYPE_LABELS[a.ruleType]} · v{a.ruleVersion}
                      </div>
                    </td>
                    <td className="px-4 py-3 whitespace-nowrap">
                      <span
                        className="px-2 py-0.5 rounded border text-[11px] font-medium whitespace-nowrap"
                        style={{ color: sev.color, backgroundColor: sev.bg, borderColor: sev.border }}
                      >
                        {sev.label}
                      </span>
                    </td>
                    <td className="px-4 py-3 whitespace-nowrap">
                      <span
                        className="px-2 py-0.5 rounded text-[11px] font-medium whitespace-nowrap"
                        style={{ color: st.color, backgroundColor: st.bg }}
                      >
                        {st.label}
                      </span>
                    </td>
                    <td className="px-4 py-3 text-right font-mono text-[12px] whitespace-nowrap text-slate-700">
                      {tempDisplay} / {peakDisplay}
                    </td>
                    <td className="px-4 py-3 text-center font-mono text-[12px] whitespace-nowrap">{a.occurrenceCount}</td>
                    <td className="px-4 py-3 text-center font-mono text-[11px] whitespace-nowrap">
                      {a.leadTimeSec !== null && a.leadTimeSec !== undefined ? (
                        <span className="text-emerald-700 font-medium">早 {a.leadTimeSec}s</span>
                      ) : (
                        <span className="text-slate-500" title={a.ruleType === 'THERMAL_SLOPE' ? '未触及静态阈值' : undefined}>
                          --
                        </span>
                      )}
                    </td>
                    <td className="px-4 py-3 text-[12px] whitespace-nowrap">
                      {a.assigneeName ? (
                        <span className="inline-flex items-center gap-1 text-slate-800 font-medium">
                          <CheckCircle2 className="w-3.5 h-3.5 text-emerald-600" /> {a.assigneeName}
                        </span>
                      ) : (
                        <span className="inline-flex items-center gap-1 text-slate-500">
                          <UserCheck className="w-3.5 h-3.5" /> 待认领
                        </span>
                      )}
                    </td>
                  </tr>
                );
              })
            )}
          </tbody>
        </table>
      </div>

      <div className="px-4 py-3 border-t border-slate-200 flex items-center justify-between text-[12px] text-slate-600 bg-slate-50/50">
        <span>
          第 {page} / {totalPages} 页 · 共 {data.total} 条（CSV 导出复用当前全部筛选条件）
        </span>
        <div className="flex items-center gap-1">
          <button
            disabled={page <= 1}
            onClick={() => setPage((p) => p - 1)}
            aria-label="上一页"
            className="p-1.5 rounded hover:bg-slate-200 disabled:opacity-35"
          >
            <ChevronLeft className="w-4 h-4" />
          </button>
          <button
            disabled={page >= totalPages}
            onClick={() => setPage((p) => p + 1)}
            aria-label="下一页"
            className="p-1.5 rounded hover:bg-slate-200 disabled:opacity-35"
          >
            <ChevronRight className="w-4 h-4" />
          </button>
        </div>
      </div>
    </div>
  );
};
