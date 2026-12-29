import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { CheckCircle2, MessageSquare, Send, UserCheck, X } from 'lucide-react';
import { api, ApiError, formatDateTime, formatDuration, formatTime } from '../api/client';
import { useAuth } from '../context/AuthContext';
import {
  ALARM_STATUS_META,
  AlarmCurveResponse,
  AlarmEventItem,
  AlarmItem,
  AssigneeUser,
  CLEAR_REASON_LABELS,
  RULE_TYPE_LABELS,
  SEVERITY_META,
} from '../types/index';
import { EChartBox } from './EChartBox';

interface AlarmDetailModalProps {
  alarmId: string | null;
  onClose: () => void;
  onChanged: () => void;
  onOpenDevice: (deviceId: string) => void;
  onToast: (msg: string) => void;
}

export const AlarmDetailModal: React.FC<AlarmDetailModalProps> = ({
  alarmId,
  onClose,
  onChanged,
  onOpenDevice,
  onToast,
}) => {
  const { canOperate } = useAuth();
  const [alarm, setAlarm] = useState<AlarmItem | null>(null);
  const [events, setEvents] = useState<AlarmEventItem[]>([]);
  const [curve, setCurve] = useState<AlarmCurveResponse | null>(null);
  const [assignees, setAssignees] = useState<AssigneeUser[]>([]);
  const [comment, setComment] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const abortRef = useRef<AbortController | null>(null);

  const load = useCallback(
    async (signal?: AbortSignal) => {
      if (!alarmId) return;
      setLoading(true);
      try {
        const requests: [
          Promise<AlarmItem>,
          Promise<AlarmEventItem[]>,
          Promise<AlarmCurveResponse>,
          Promise<AssigneeUser[]>,
        ] = [
          api.get<AlarmItem>(`/api/v1/alarms/${alarmId}`, { signal }),
          api.get<AlarmEventItem[]>(`/api/v1/alarms/${alarmId}/events`, { signal }),
          api.get<AlarmCurveResponse>(`/api/v1/alarms/${alarmId}/curve`, { signal }),
          canOperate ? api.get<AssigneeUser[]>('/api/v1/users/assignees', { signal }) : Promise.resolve([]),
        ];
        const [a, ev, c, users] = await Promise.all(requests);
        if (signal?.aborted) return;
        setAlarm(a);
        setEvents(ev);
        setCurve(c);
        setAssignees(users);
      } catch (err) {
        if (signal?.aborted || (err instanceof DOMException && err.name === 'AbortError')) return;
        setError(err instanceof Error ? err.message : '加载告警详情失败');
      } finally {
        if (!signal?.aborted) setLoading(false);
      }
    },
    [alarmId, canOperate],
  );

  useEffect(() => {
    abortRef.current?.abort();
    if (!alarmId) {
      setAlarm(null);
      setEvents([]);
      setCurve(null);
      setAssignees([]);
      setComment('');
      setError(null);
      return;
    }

    const ctrl = new AbortController();
    abortRef.current = ctrl;
    setAlarm(null);
    setEvents([]);
    setCurve(null);
    setComment('');
    setError(null);
    load(ctrl.signal);

    return () => {
      ctrl.abort();
    };
  }, [alarmId, load]);

  useEffect(() => {
    if (!alarmId) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [alarmId, onClose]);

  const curveOption = useMemo(() => {
    const pts = [...(curve?.points ?? [])].sort((a, b) => a.ts - b.ts);
    if (pts.length === 0) return {};
    const trigThreshold = curve?.ruleType === 'HIGH_TEMPERATURE' ? curve.ruleConfig?.triggerThreshold : undefined;
    return {
      color: ['#305680'],
      tooltip: { trigger: 'axis', backgroundColor: '#fff', borderColor: '#e2e8f0', textStyle: { fontSize: 12 } },
      grid: { left: 16, right: 24, top: 26, bottom: 12, containLabel: true },
      xAxis: {
        type: 'category',
        data: pts.map((p) => formatTime(p.ts)),
        boundaryGap: false,
        axisLabel: { fontSize: 10, color: '#64748b', hideOverlap: true, alignMaxLabel: 'right', alignMinLabel: 'left' },
      },
      yAxis: {
        type: 'value',
        scale: true,
        min: (v: { min: number }) =>
          Math.floor((trigThreshold !== undefined ? Math.min(v.min, trigThreshold) : v.min) - 3),
        max: (v: { max: number }) =>
          Math.ceil((trigThreshold !== undefined ? Math.max(v.max, trigThreshold) : v.max) + 3),
        axisLabel: { fontSize: 10, color: '#64748b', formatter: '{value}°C' },
        splitLine: { lineStyle: { color: '#f1f5f9' } },
      },
      series: [
        {
          name: 'GPU 温度 (°C)',
          type: 'line',
          smooth: false,
          showSymbol: false,
          data: pts.map((p) => p.temperatureC),
          itemStyle: { color: '#305680' },
          lineStyle: { width: 2, color: '#305680' },
          areaStyle: { color: 'rgba(48,86,128,0.08)' },
          markLine: trigThreshold !== undefined
            ? {
                silent: true,
                symbol: 'none',
                animation: false,
                lineStyle: { color: 'rgb(209,39,48)', type: 'dashed' },
                label: {
                  formatter: `阈值 ${trigThreshold}°C`,
                  color: 'rgb(209,39,48)',
                  fontSize: 10,
                  position: 'insideStartTop',
                },
                data: [{ yAxis: trigThreshold }],
              }
            : undefined,
        },
      ],
    };
  }, [curve]);

  if (!alarmId) return null;

  const runAction = async (fn: () => Promise<unknown>, okMsg: string) => {
    setError(null);
    try {
      await fn();
      onToast(okMsg);
      await load();
      onChanged();
    } catch (err) {
      if (err instanceof ApiError && err.status === 409) {
        setError(`操作冲突 (${err.code})：${err.message}，已刷新最新状态。`);
        await load();
        onChanged();
      } else {
        setError(err instanceof Error ? err.message : '操作失败');
      }
    }
  };

  const handleComment = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!comment.trim()) return;
    await runAction(() => api.post(`/api/v1/alarms/${alarmId}/comments`, { message: comment }), '已添加备注');
    setComment('');
  };

  const sev = alarm ? SEVERITY_META[alarm.severity] : null;
  const st = alarm ? ALARM_STATUS_META[alarm.status] : null;

  const trigTempDisplay =
    alarm && alarm.triggerTempC !== null && alarm.triggerTempC !== undefined ? `${alarm.triggerTempC}°C` : '--';
  const peakTempDisplay =
    alarm && alarm.peakTempC !== null && alarm.peakTempC !== undefined ? `${alarm.peakTempC}°C` : '--';

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/40">
      <div
        role="dialog"
        aria-modal="true"
        aria-labelledby="alarm-modal-title"
        className="bg-white w-full max-w-[760px] max-h-[92vh] rounded shadow-2xl flex flex-col overflow-hidden animate-fade-in"
      >
        <div className="bg-[#305680] text-white px-5 py-4 flex items-start justify-between shrink-0">
          <div className="min-w-0">
            <div className="flex items-center gap-2 flex-wrap">
              <h2 id="alarm-modal-title" className="text-[16px] font-medium">
                告警详情
              </h2>
              {sev && (
                <span className="px-2 py-0.5 rounded text-[11px] font-medium bg-white whitespace-nowrap" style={{ color: sev.color }}>
                  {sev.label}
                </span>
              )}
              {st && <span className="px-2 py-0.5 rounded text-[11px] bg-white/15 whitespace-nowrap">{st.label}</span>}
              {alarm?.suppressed && <span className="px-2 py-0.5 rounded text-[11px] bg-[#527dad] whitespace-nowrap">维护期已抑制通知</span>}
            </div>
            <p className="text-[12px] text-[#a7c1de] mt-1">{alarm?.title ?? (loading ? '加载中...' : '告警信息')}</p>
          </div>
          <button onClick={onClose} aria-label="关闭告警详情" className="p-1 rounded-full hover:bg-white/15 shrink-0">
            <X className="w-5 h-5" />
          </button>
        </div>

        <div className="flex-1 overflow-y-auto tb-scroll p-5 space-y-4">
          {error && (
            <div role="alert" className="p-3 rounded bg-red-50 border border-red-200 text-red-700 text-[12px] flex items-center justify-between gap-2">
              <span>{error}</span>
              <button onClick={() => load()} className="px-2 py-0.5 rounded border border-red-300 bg-white text-[11px] shrink-0">
                刷新
              </button>
            </div>
          )}

          {alarm && (
            <>
              <div className="grid grid-cols-2 sm:grid-cols-4 gap-2.5 text-[12px]">
                <div className="p-2.5 rounded bg-slate-50 border border-slate-200">
                  <div className="text-slate-500">设备 / GPU</div>
                  <button
                    onClick={() => {
                      onClose();
                      onOpenDevice(alarm.deviceId);
                    }}
                    className="mt-1 font-mono font-medium text-[#305680] hover:underline text-left"
                  >
                    {alarm.deviceName}
                  </button>
                  <div className="text-[11px] text-slate-500">{alarm.gpuLabel ?? '整机级告警'}</div>
                </div>
                <div className="p-2.5 rounded bg-slate-50 border border-slate-200">
                  <div className="text-slate-500">持续 / 触发次数</div>
                  <div className="mt-1 font-mono font-medium text-slate-800">
                    {formatDuration(alarm.startedAt, alarm.clearedAt ?? Date.now())}
                  </div>
                  <div className="text-[11px] text-slate-500">累计 {alarm.occurrenceCount} 次</div>
                </div>
                <div className="p-2.5 rounded bg-slate-50 border border-slate-200">
                  <div className="text-slate-500">触发 / 峰值</div>
                  <div className="mt-1 font-mono font-medium text-slate-800">
                    {trigTempDisplay} / {peakTempDisplay}
                  </div>
                  <div className="text-[11px] text-slate-500">
                    {alarm.leadTimeSec !== null && alarm.leadTimeSec !== undefined
                      ? `真实提前 ${alarm.leadTimeSec}s`
                      : alarm.clearReason
                      ? CLEAR_REASON_LABELS[alarm.clearReason] ?? alarm.clearReason
                      : '活跃中'}
                  </div>
                </div>
                <div className="p-2.5 rounded bg-slate-50 border border-slate-200">
                  <div className="text-slate-500">负责人 (v{alarm.actionVersion})</div>
                  <div className="mt-1 font-medium text-slate-800">{alarm.assigneeName ?? '待认领'}</div>
                </div>
              </div>

              <div className="p-3 rounded bg-slate-50 border border-slate-200 text-[12px]">
                <div className="text-slate-600 font-medium mb-1">
                  触发时规则快照：{alarm.ruleName}（{RULE_TYPE_LABELS[alarm.ruleType]} · v{alarm.ruleVersion}）
                </div>
                <div className="font-mono text-[11px] text-slate-700 break-all">{JSON.stringify(alarm.ruleConfigSnapshot)}</div>
              </div>

              {canOperate && (
                <div className="flex flex-wrap items-center gap-2">
                  <button
                    disabled={Boolean(alarm.assigneeId) || Boolean(alarm.clearedAt)}
                    onClick={() =>
                      runAction(() => api.post(`/api/v1/alarms/${alarm.id}/claim`, { expectedVersion: alarm.actionVersion }), '已认领告警')
                    }
                    className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded bg-[#305680] hover:bg-[#527dad] disabled:bg-slate-200 disabled:text-slate-500 text-white text-[13px] font-medium"
                  >
                    <UserCheck className="w-4 h-4" /> 认领
                  </button>

                  {!alarm.clearedAt && (
                    <select
                      aria-label="指派或转派负责人"
                      value={alarm.assigneeId ?? ''}
                      onChange={(e) => {
                        if (!e.target.value) return;
                        runAction(
                          () =>
                            api.put(`/api/v1/alarms/${alarm.id}/assignee`, {
                              assigneeId: e.target.value,
                              expectedVersion: alarm.actionVersion,
                            }),
                          '已更新负责人',
                        );
                      }}
                      className="px-2.5 py-1.5 rounded border border-slate-300 bg-white text-[12px]"
                    >
                      <option value="">指派 / 转派给...</option>
                      {assignees.map((u) => (
                        <option key={u.id} value={u.id}>
                          {u.displayName}
                        </option>
                      ))}
                    </select>
                  )}

                  <button
                    disabled={Boolean(alarm.ackAt)}
                    onClick={() =>
                      runAction(() => api.post(`/api/v1/alarms/${alarm.id}/ack`, { expectedVersion: alarm.actionVersion }), '已确认告警')
                    }
                    className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded border border-[#305680] text-[#305680] disabled:opacity-40 text-[13px]"
                  >
                    <CheckCircle2 className="w-4 h-4" /> {alarm.ackAt ? '已确认' : '确认 (ACK)'}
                  </button>

                  <button
                    disabled={Boolean(alarm.clearedAt)}
                    onClick={() =>
                      runAction(() => api.post(`/api/v1/alarms/${alarm.id}/clear`, { expectedVersion: alarm.actionVersion }), '已手动清除告警')
                    }
                    className="px-3 py-1.5 rounded border border-emerald-600 text-emerald-700 disabled:opacity-40 text-[13px]"
                  >
                    {alarm.clearedAt ? '已清除' : '清除'}
                  </button>
                </div>
              )}

              <div className="tb-card p-3.5">
                <div className="text-[13px] font-medium text-slate-800 mb-1">告警前后温度曲线</div>
                {curve && curve.points.length > 0 ? (
                  <EChartBox option={curveOption} height={180} />
                ) : (
                  <div className="h-24 flex items-center justify-center text-slate-400 text-[12px]">该时段暂无历史遥测点</div>
                )}
              </div>

              <div className="pt-2 border-t border-slate-200">
                <h3 className="text-[13px] font-medium text-slate-800 flex items-center gap-1.5 mb-2.5">
                  <MessageSquare className="w-4 h-4 text-[#305680]" /> 告警活动时间线
                </h3>
                <div className="space-y-2 max-h-44 overflow-y-auto tb-scroll pr-1">
                  {events.map((ev) => (
                    <div key={ev.id} className="p-2.5 rounded border border-slate-200 bg-slate-50 text-[12px]">
                      <div className="flex justify-between gap-2 text-[11px] mb-1">
                        <span className="font-medium text-slate-800">
                          {ev.actorName} · {ev.eventType}
                        </span>
                        <span className="font-mono text-slate-500">{formatDateTime(ev.createdAt)}</span>
                      </div>
                      <div className="text-slate-700">{ev.message}</div>
                    </div>
                  ))}
                </div>

                {canOperate && (
                  <form onSubmit={handleComment} className="mt-3 flex gap-2">
                    <input
                      value={comment}
                      onChange={(e) => setComment(e.target.value)}
                      placeholder="记录排查与处置备注..."
                      className="flex-1 px-3 py-1.5 border border-slate-300 rounded text-[13px] focus:outline-none focus:border-[#305680]"
                    />
                    <button
                      type="submit"
                      className="px-3.5 py-1.5 rounded bg-[#305680] hover:bg-[#527dad] text-white text-[13px] inline-flex items-center gap-1"
                    >
                      <Send className="w-3.5 h-3.5" /> 提交
                    </button>
                  </form>
                )}
              </div>
            </>
          )}
        </div>
      </div>
    </div>
  );
};
