import React, { useCallback, useEffect, useState } from 'react';
import { Edit2, Plus, RefreshCw, SlidersHorizontal, Trash2, X } from 'lucide-react';
import { api } from '../api/client';
import { useAuth } from '../context/AuthContext';
import {
  AlarmRuleItem,
  AlarmSeverity,
  DeviceItem,
  PageResponse,
  RULE_TYPE_LABELS,
  RackItem,
  RuleType,
  SEVERITY_META,
  ScopeType,
} from '../types/index';

interface RulesPageProps {
  onToast: (msg: string) => void;
}

function defaultMinSpan(windowSec: number): number {
  return Math.min(windowSec, Math.max(10, Number((windowSec * 0.5).toFixed(1))));
}

export const RulesPage: React.FC<RulesPageProps> = ({ onToast }) => {
  const { isAdmin } = useAuth();
  const [rules, setRules] = useState<AlarmRuleItem[]>([]);
  const [racks, setRacks] = useState<RackItem[]>([]);
  const [devices, setDevices] = useState<DeviceItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<AlarmRuleItem | null>(null);
  const [error, setError] = useState<string | null>(null);

  const [form, setForm] = useState({
    name: '',
    ruleType: 'HIGH_TEMPERATURE' as RuleType,
    scopeType: 'RACK' as ScopeType,
    scopeId: '',
    severity: 'CRITICAL' as AlarmSeverity,
    notifyEnabled: true,
    notifyMinSeverity: 'MAJOR' as AlarmSeverity,
    notifyRepeatMin: 30,
    notifyOnRecovery: true,
    triggerThreshold: 85,
    clearThreshold: 80,
    windowSec: 30,
    minSpanSec: 15,
    triggerConsecutive: 3,
    clearConsecutive: 3,
    minSamples: 5,
    timeoutMultiplier: 1.0,
  });

  const load = useCallback(async (signal?: AbortSignal) => {
    setLoading(true);
    try {
      const [r, rk, dv] = await Promise.all([
        api.get<AlarmRuleItem[]>('/api/v1/alarm-rules', { signal }),
        api.get<RackItem[]>('/api/v1/racks', { signal }),
        api.get<PageResponse<DeviceItem>>('/api/v1/devices?page=1&size=100', { signal }),
      ]);
      if (signal?.aborted) return;
      setRules(r);
      setRacks(rk);
      setDevices(dv.items);
      setLoadError(null);
    } catch (err) {
      if (signal?.aborted || (err instanceof DOMException && err.name === 'AbortError')) return;
      setLoadError(err instanceof Error ? err.message : '采集失败');
    } finally {
      if (!signal?.aborted) setLoading(false);
    }
  }, []);

  useEffect(() => {
    const ctrl = new AbortController();
    load(ctrl.signal);
    return () => ctrl.abort();
  }, [load]);

  useEffect(() => {
    if (!modalOpen) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setModalOpen(false);
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [modalOpen]);

  const openCreate = () => {
    setEditing(null);
    setForm({
      name: '',
      ruleType: 'HIGH_TEMPERATURE',
      scopeType: 'RACK',
      scopeId: racks[0]?.id ?? '',
      severity: 'CRITICAL',
      notifyEnabled: true,
      notifyMinSeverity: 'MAJOR',
      notifyRepeatMin: 30,
      notifyOnRecovery: true,
      triggerThreshold: 82,
      clearThreshold: 77,
      windowSec: 30,
      minSpanSec: 15,
      triggerConsecutive: 3,
      clearConsecutive: 3,
      minSamples: 5,
      timeoutMultiplier: 1.0,
    });
    setError(null);
    setModalOpen(true);
  };

  const openEdit = (r: AlarmRuleItem) => {
    const win = Number(r.config.windowSec ?? 30);
    setEditing(r);
    setForm({
      name: r.name,
      ruleType: r.ruleType,
      scopeType: r.scopeType,
      scopeId: r.scopeId ?? '',
      severity: r.severity,
      notifyEnabled: r.notifyEnabled,
      notifyMinSeverity: r.notifyMinSeverity ?? 'MAJOR',
      notifyRepeatMin: Number(r.notifyRepeatMin ?? 30),
      notifyOnRecovery: r.notifyOnRecovery ?? true,
      triggerThreshold: Number(r.config.triggerThreshold ?? 85),
      clearThreshold: Number(r.config.clearThreshold ?? 80),
      windowSec: win,
      minSpanSec: Number(r.config.minSpanSec ?? defaultMinSpan(win)),
      triggerConsecutive: Number(r.config.triggerConsecutive ?? 3),
      clearConsecutive: Number(r.config.clearConsecutive ?? 3),
      minSamples: Number(r.config.minSamples ?? 5),
      timeoutMultiplier: Number(r.config.timeoutMultiplier ?? 1.0),
    });
    setError(null);
    setModalOpen(true);
  };

  const handleSave = async (e: React.FormEvent) => {
    e.preventDefault();
    setError(null);
    const config =
      form.ruleType === 'HIGH_TEMPERATURE'
        ? {
            triggerThreshold: Number(form.triggerThreshold),
            clearThreshold: Number(form.clearThreshold),
            triggerConsecutive: Number(form.triggerConsecutive),
            clearConsecutive: Number(form.clearConsecutive),
          }
        : form.ruleType === 'THERMAL_SLOPE'
        ? {
            windowSec: Number(form.windowSec),
            minSpanSec: Number(form.minSpanSec),
            triggerThreshold: Number(form.triggerThreshold),
            clearThreshold: Number(form.clearThreshold),
            triggerConsecutive: Number(form.triggerConsecutive),
            clearConsecutive: Number(form.clearConsecutive),
            minSamples: Number(form.minSamples),
          }
        : { timeoutMultiplier: Number(form.timeoutMultiplier) };

    const body = {
      name: form.name,
      ruleType: form.ruleType,
      scopeType: form.scopeType,
      scopeId: form.scopeType === 'GLOBAL' ? null : form.scopeId,
      severity: form.severity,
      enabled: editing ? editing.enabled : true,
      notifyEnabled: form.notifyEnabled,
      notifyMinSeverity: form.notifyMinSeverity,
      notifyRepeatMin: Number(form.notifyRepeatMin),
      notifyOnRecovery: form.notifyOnRecovery,
      config,
    };

    try {
      if (editing) {
        await api.patch(`/api/v1/alarm-rules/${editing.id}`, body);
        onToast(`已更新规则 ${form.name}（滑动窗口缓存已自动重建）`);
      } else {
        await api.post('/api/v1/alarm-rules', body);
        onToast(`已创建规则 ${form.name}`);
      }
      setModalOpen(false);
      load();
    } catch (err) {
      setError(err instanceof Error ? err.message : '保存失败');
    }
  };

  const toggleRule = async (r: AlarmRuleItem) => {
    try {
      await api.patch(`/api/v1/alarm-rules/${r.id}/enabled`, { enabled: !r.enabled });
      onToast(`规则 ${r.name} 已${!r.enabled ? '启用' : '停用'}`);
      load();
    } catch (err) {
      onToast(err instanceof Error ? err.message : '切换失败');
    }
  };

  const deleteRule = async (r: AlarmRuleItem) => {
    if (!window.confirm(`确定归档规则「${r.name}」吗？`)) return;
    try {
      await api.del(`/api/v1/alarm-rules/${r.id}`);
      onToast(`已归档规则 ${r.name}`);
      load();
    } catch (err) {
      onToast(err instanceof Error ? err.message : '删除失败');
    }
  };

  return (
    <div className="space-y-4 animate-fade-in">
      <div className="tb-card p-4 flex flex-wrap items-center justify-between gap-3">
        <div>
          <h2 className="text-[16px] font-medium text-slate-800 flex items-center gap-2">
            <SlidersHorizontal className="w-5 h-5 text-[#305680]" /> 告警规则管理
          </h2>
          <p className="text-[12px] text-slate-500 mt-0.5">
            同类型规则按作用域优先级生效：<strong>设备级 &gt; 机柜级 &gt; 全局级</strong>（修改规则后实时重建滑窗状态）
          </p>
        </div>
        <div className="flex items-center gap-2">
          <button
            onClick={() => load()}
            className="p-2 rounded border border-slate-300 hover:bg-slate-50 text-slate-600"
            title="刷新"
            aria-label="刷新告警规则"
          >
            <RefreshCw className={`w-4 h-4 ${loading ? 'animate-spin' : ''}`} />
          </button>
          {isAdmin && (
            <button onClick={openCreate} className="inline-flex items-center gap-1.5 px-3.5 py-2 rounded bg-[#305680] hover:bg-[#527dad] text-white text-[13px] font-medium">
              <Plus className="w-4 h-4" /> 新建作用域规则
            </button>
          )}
        </div>
      </div>

      {loadError && (
        <div role="alert" className="p-3 rounded bg-red-50 border border-red-200 text-red-700 text-[13px] flex items-center justify-between">
          <span>采集失败：{loadError}</span>
          <button onClick={() => load()} className="px-2.5 py-1 rounded bg-white border border-red-300 text-[12px]">重试</button>
        </div>
      )}

      <div className="tb-card overflow-x-auto">
        <table className="w-full text-[13px] min-w-[960px]">
          <thead className="bg-slate-50 border-b border-slate-200 text-slate-600 text-left text-[12px] whitespace-nowrap">
            <tr>
              <th className="px-4 py-3 font-medium">规则名称</th>
              <th className="px-4 py-3 font-medium">类型</th>
              <th className="px-4 py-3 font-medium">作用域</th>
              <th className="px-4 py-3 font-medium">级别</th>
              <th className="px-4 py-3 font-medium">核心阈值与迟滞带</th>
              <th className="px-4 py-3 font-medium text-center">版本</th>
              <th className="px-4 py-3 font-medium text-center">状态</th>
              {isAdmin && <th className="px-4 py-3 font-medium text-right">操作</th>}
            </tr>
          </thead>
          <tbody className="divide-y divide-slate-100">
            {rules.length === 0 ? (
              <tr>
                <td colSpan={isAdmin ? 8 : 7} className="px-4 py-10 text-center text-slate-500">
                  {loadError ? '规则加载失败' : loading ? '正在加载告警规则...' : '暂无告警规则'}
                </td>
              </tr>
            ) : (
              rules.map((r) => {
                const sev = SEVERITY_META[r.severity];
                return (
                  <tr key={r.id} className="hover:bg-slate-50">
                    <td className="px-4 py-3 font-medium text-slate-800">{r.name}</td>
                    <td className="px-4 py-3 whitespace-nowrap text-slate-600">{RULE_TYPE_LABELS[r.ruleType]}</td>
                    <td className="px-4 py-3 whitespace-nowrap font-mono text-[12px]">
                      <span className="px-1.5 py-0.5 rounded bg-slate-100 text-[#305680] mr-1">{r.scopeType}</span>
                      {r.scopeLabel}
                    </td>
                    <td className="px-4 py-3 whitespace-nowrap">
                      <span
                        className="px-2 py-0.5 rounded border text-[11px] font-medium whitespace-nowrap"
                        style={{ color: sev.color, backgroundColor: sev.bg, borderColor: sev.border }}
                      >
                        {sev.label}
                      </span>
                    </td>
                    <td className="px-4 py-3 font-mono text-[12px] text-slate-700">
                      {r.ruleType === 'HIGH_TEMPERATURE' && (
                        <>触发 ≥ {r.config.triggerThreshold}°C（连续{r.config.triggerConsecutive}次） / 恢复 ≤ {r.config.clearThreshold}°C</>
                      )}
                      {r.ruleType === 'THERMAL_SLOPE' && (
                        <>
                          窗口 {r.config.windowSec}s · 最小跨度 {r.config.minSpanSec ?? defaultMinSpan(Number(r.config.windowSec ?? 30))}s · 触发 ≥ {r.config.triggerThreshold}°C/s / 恢复 ≤ {r.config.clearThreshold}°C/s
                        </>
                      )}
                      {r.ruleType === 'DEVICE_OFFLINE' && (
                        <>按设备配置的 offline_timeout_sec × {r.config.timeoutMultiplier ?? 1} 超时判定</>
                      )}
                    </td>
                    <td className="px-4 py-3 text-center font-mono text-[12px]">v{r.version}</td>
                    <td className="px-4 py-3 text-center whitespace-nowrap">
                      {isAdmin ? (
                        <button
                          onClick={() => toggleRule(r)}
                          className={`px-2 py-0.5 rounded text-[11px] font-medium whitespace-nowrap ${
                            r.enabled ? 'bg-emerald-50 text-emerald-700 border border-emerald-200' : 'bg-slate-100 text-slate-600 border border-slate-200'
                          }`}
                        >
                          {r.enabled ? '生效中' : '已停用'}
                        </button>
                      ) : (
                        <span className={`px-2 py-0.5 rounded text-[11px] whitespace-nowrap ${r.enabled ? 'bg-emerald-50 text-emerald-700' : 'bg-slate-100 text-slate-600'}`}>
                          {r.enabled ? '生效中' : '已停用'}
                        </span>
                      )}
                    </td>
                    {isAdmin && (
                      <td className="px-4 py-3 text-right whitespace-nowrap">
                        <button onClick={() => openEdit(r)} className="p-1.5 rounded hover:bg-slate-100 text-[#305680]" title="编辑" aria-label={`编辑规则 ${r.name}`}>
                          <Edit2 className="w-4 h-4" />
                        </button>
                        {r.scopeType !== 'GLOBAL' && (
                          <button onClick={() => deleteRule(r)} className="p-1.5 rounded hover:bg-red-50 text-red-600 ml-1" title="删除" aria-label={`删除规则 ${r.name}`}>
                            <Trash2 className="w-4 h-4" />
                          </button>
                        )}
                      </td>
                    )}
                  </tr>
                );
              })
            )}
          </tbody>
        </table>
      </div>

      {modalOpen && (
        <div className="fixed inset-0 z-50 bg-black/40 flex items-center justify-center p-4">
          <div role="dialog" aria-modal="true" aria-labelledby="rule-modal-title" className="bg-white rounded shadow-xl w-full max-w-[560px] max-h-[92vh] flex flex-col overflow-hidden animate-fade-in">
            <div className="bg-[#305680] text-white px-5 py-3.5 flex items-center justify-between shrink-0">
              <span id="rule-modal-title" className="font-medium">{editing ? `编辑规则：${editing.name}` : '新建告警规则'}</span>
              <button onClick={() => setModalOpen(false)} aria-label="关闭规则弹窗" className="p-1 rounded hover:bg-white/15">
                <X className="w-4 h-4" />
              </button>
            </div>
            <form onSubmit={handleSave} className="p-5 space-y-3 text-[13px] overflow-y-auto tb-scroll">
              {error && <div className="p-2.5 rounded bg-red-50 text-red-700 border border-red-200 text-[12px]">{error}</div>}
              <div>
                <label htmlFor="rule-name" className="block text-[12px] text-slate-600 mb-1">规则名称 *</label>
                <input id="rule-name" required value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} className="w-full px-3 py-1.5 border border-slate-300 rounded" />
              </div>
              <div className="grid grid-cols-2 gap-3">
                <div>
                  <label htmlFor="rule-type" className="block text-[12px] text-slate-600 mb-1">规则类型</label>
                  <select
                    id="rule-type"
                    disabled={Boolean(editing)}
                    value={form.ruleType}
                    onChange={(e) => {
                      const rt = e.target.value as RuleType;
                      setForm({
                        ...form,
                        ruleType: rt,
                        triggerThreshold: rt === 'THERMAL_SLOPE' ? 0.4 : 85,
                        clearThreshold: rt === 'THERMAL_SLOPE' ? 0.2 : 80,
                      });
                    }}
                    className="w-full px-2 py-1.5 border border-slate-300 rounded bg-white disabled:bg-slate-100"
                  >
                    <option value="HIGH_TEMPERATURE">静态高温阈值</option>
                    <option value="THERMAL_SLOPE">快速温升斜率</option>
                    <option value="DEVICE_OFFLINE">设备心跳超时</option>
                  </select>
                </div>
                <div>
                  <label htmlFor="rule-severity" className="block text-[12px] text-slate-600 mb-1">告警级别</label>
                  <select id="rule-severity" value={form.severity} onChange={(e) => setForm({ ...form, severity: e.target.value as AlarmSeverity })} className="w-full px-2 py-1.5 border border-slate-300 rounded bg-white">
                    <option value="CRITICAL">严重</option>
                    <option value="MAJOR">主要</option>
                    <option value="MINOR">次要</option>
                    <option value="WARNING">预警</option>
                  </select>
                </div>
              </div>

              {!editing && (
                <div className="grid grid-cols-2 gap-3">
                  <div>
                    <label className="block text-[12px] text-slate-600 mb-1">作用域</label>
                    <select value={form.scopeType} onChange={(e) => setForm({ ...form, scopeType: e.target.value as ScopeType, scopeId: '' })} className="w-full px-2 py-1.5 border border-slate-300 rounded bg-white">
                      <option value="RACK">机柜级 (RACK)</option>
                      <option value="DEVICE">设备级 (DEVICE)</option>
                    </select>
                  </div>
                  <div>
                    <label className="block text-[12px] text-slate-600 mb-1">目标对象 *</label>
                    <select required value={form.scopeId} onChange={(e) => setForm({ ...form, scopeId: e.target.value })} className="w-full px-2 py-1.5 border border-slate-300 rounded bg-white">
                      <option value="">请选择...</option>
                      {form.scopeType === 'RACK'
                        ? racks.map((rk) => (
                            <option key={rk.id} value={rk.id}>
                              {rk.code} · {rk.name}
                            </option>
                          ))
                        : devices.map((dv) => (
                            <option key={dv.id} value={dv.id}>
                              {dv.name}
                            </option>
                          ))}
                    </select>
                  </div>
                </div>
              )}

              {form.ruleType === 'DEVICE_OFFLINE' ? (
                <div className="bg-slate-50 p-3 rounded border border-slate-200">
                  <label htmlFor="rule-timeout-multiplier" className="block text-[12px] text-slate-600 mb-1">
                    离线超时倍率 (timeoutMultiplier)
                  </label>
                  <input
                    id="rule-timeout-multiplier"
                    type="number"
                    min="0.5"
                    max="10"
                    step="0.1"
                    value={form.timeoutMultiplier}
                    onChange={(e) => setForm({ ...form, timeoutMultiplier: Number(e.target.value) })}
                    className="w-full px-2.5 py-1.5 border border-slate-300 rounded bg-white font-mono"
                  />
                  <p className="text-[11px] text-slate-500 mt-1">
                    实际离线判定时长 = 设备配置的 offlineTimeoutSec × 倍率
                  </p>
                </div>
              ) : (
                <div className="grid grid-cols-2 gap-3 bg-slate-50 p-3 rounded border border-slate-200">
                  <div>
                    <label htmlFor="rule-trigger-threshold" className="block text-[12px] text-slate-600 mb-1">
                      触发阈值 {form.ruleType === 'THERMAL_SLOPE' ? '(°C/s)' : '(°C)'}
                    </label>
                    <input
                      id="rule-trigger-threshold"
                      type="number"
                      step={form.ruleType === 'THERMAL_SLOPE' ? '0.05' : '0.5'}
                      value={form.triggerThreshold}
                      onChange={(e) => setForm({ ...form, triggerThreshold: Number(e.target.value) })}
                      className="w-full px-2.5 py-1.5 border border-slate-300 rounded bg-white font-mono"
                    />
                  </div>
                  <div>
                    <label htmlFor="rule-clear-threshold" className="block text-[12px] text-slate-600 mb-1">
                      恢复阈值（迟滞带）{form.ruleType === 'THERMAL_SLOPE' ? '(°C/s)' : '(°C)'}
                    </label>
                    <input
                      id="rule-clear-threshold"
                      type="number"
                      step={form.ruleType === 'THERMAL_SLOPE' ? '0.05' : '0.5'}
                      value={form.clearThreshold}
                      onChange={(e) => setForm({ ...form, clearThreshold: Number(e.target.value) })}
                      className="w-full px-2.5 py-1.5 border border-slate-300 rounded bg-white font-mono"
                    />
                  </div>
                  <div>
                    <label htmlFor="rule-trigger-consecutive" className="block text-[12px] text-slate-600 mb-1">连续触发次数</label>
                    <input
                      id="rule-trigger-consecutive"
                      type="number"
                      min="1"
                      max="20"
                      value={form.triggerConsecutive}
                      onChange={(e) => setForm({ ...form, triggerConsecutive: Number(e.target.value) })}
                      className="w-full px-2.5 py-1.5 border border-slate-300 rounded bg-white font-mono"
                    />
                  </div>
                  <div>
                    <label htmlFor="rule-clear-consecutive" className="block text-[12px] text-slate-600 mb-1">连续恢复次数</label>
                    <input
                      id="rule-clear-consecutive"
                      type="number"
                      min="1"
                      max="20"
                      value={form.clearConsecutive}
                      onChange={(e) => setForm({ ...form, clearConsecutive: Number(e.target.value) })}
                      className="w-full px-2.5 py-1.5 border border-slate-300 rounded bg-white font-mono"
                    />
                  </div>
                  {form.ruleType === 'THERMAL_SLOPE' && (
                    <>
                      <div>
                        <label htmlFor="rule-window-sec" className="block text-[12px] text-slate-600 mb-1">滑窗长度 (s)</label>
                        <input
                          id="rule-window-sec"
                          type="number"
                          min="5"
                          max="300"
                          value={form.windowSec}
                          onChange={(e) => setForm({ ...form, windowSec: Number(e.target.value) })}
                          className="w-full px-2.5 py-1.5 border border-slate-300 rounded bg-white font-mono"
                        />
                      </div>
                      <div>
                        <label htmlFor="rule-min-span-sec" className="block text-[12px] text-slate-600 mb-1">最小时间跨度 minSpanSec (s)</label>
                        <input
                          id="rule-min-span-sec"
                          type="number"
                          min="1"
                          max={form.windowSec}
                          step="0.5"
                          value={form.minSpanSec}
                          onChange={(e) => setForm({ ...form, minSpanSec: Number(e.target.value) })}
                          className="w-full px-2.5 py-1.5 border border-slate-300 rounded bg-white font-mono"
                        />
                      </div>
                      <div className="col-span-2">
                        <label htmlFor="rule-min-samples" className="block text-[12px] text-slate-600 mb-1">最少样本数 (minSamples)</label>
                        <input
                          id="rule-min-samples"
                          type="number"
                          min="2"
                          max="60"
                          value={form.minSamples}
                          onChange={(e) => setForm({ ...form, minSamples: Number(e.target.value) })}
                          className="w-full px-2.5 py-1.5 border border-slate-300 rounded bg-white font-mono"
                        />
                      </div>
                    </>
                  )}
                </div>
              )}

              <div className="bg-slate-50 p-3 rounded border border-slate-200 space-y-2.5">
                <div className="flex items-center justify-between flex-wrap gap-2">
                  <label className="inline-flex items-center gap-2 text-[12px] text-slate-700 font-medium">
                    <input
                      type="checkbox"
                      checked={form.notifyEnabled}
                      onChange={(e) => setForm({ ...form, notifyEnabled: e.target.checked })}
                    />
                    启用外部 Webhook 通知出箱记录
                  </label>
                  <label className="inline-flex items-center gap-2 text-[12px] text-slate-700">
                    <input
                      type="checkbox"
                      checked={form.notifyOnRecovery}
                      onChange={(e) => setForm({ ...form, notifyOnRecovery: e.target.checked })}
                    />
                    恢复时通知 (notifyOnRecovery)
                  </label>
                </div>
                <div className="grid grid-cols-2 gap-3">
                  <div>
                    <label htmlFor="rule-notify-severity" className="block text-[11px] text-slate-600 mb-1">最低通知级别</label>
                    <select
                      id="rule-notify-severity"
                      value={form.notifyMinSeverity}
                      onChange={(e) => setForm({ ...form, notifyMinSeverity: e.target.value as AlarmSeverity })}
                      className="w-full px-2 py-1.5 border border-slate-300 rounded bg-white text-[12px]"
                    >
                      <option value="CRITICAL">严重 (CRITICAL)</option>
                      <option value="MAJOR">主要 (MAJOR)</option>
                      <option value="MINOR">次要 (MINOR)</option>
                      <option value="WARNING">预警 (WARNING)</option>
                    </select>
                  </div>
                  <div>
                    <label htmlFor="rule-notify-repeat" className="block text-[11px] text-slate-600 mb-1">重复抑制周期 (分钟)</label>
                    <input
                      id="rule-notify-repeat"
                      type="number"
                      min="1"
                      max="1440"
                      value={form.notifyRepeatMin}
                      onChange={(e) => setForm({ ...form, notifyRepeatMin: Number(e.target.value) })}
                      className="w-full px-2.5 py-1.5 border border-slate-300 rounded bg-white font-mono text-[12px]"
                    />
                  </div>
                </div>
              </div>

              <div className="flex justify-end gap-2 pt-2">
                <button type="button" onClick={() => setModalOpen(false)} className="px-4 py-1.5 rounded border border-slate-300 text-slate-700">
                  取消
                </button>
                <button type="submit" className="px-4 py-1.5 rounded bg-[#305680] hover:bg-[#527dad] text-white font-medium">
                  保存并生效
                </button>
              </div>
            </form>
          </div>
        </div>
      )}
    </div>
  );
};
