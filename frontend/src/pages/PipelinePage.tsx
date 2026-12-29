import React, { useCallback, useEffect, useState } from 'react';
import { Activity, ArrowRight, Database, Filter, GitBranch, Radio, RefreshCw, ShieldAlert, TrendingUp } from 'lucide-react';
import { api, formatRelative } from '../api/client';
import { PipelineStatus } from '../types/index';

export const PipelinePage: React.FC = () => {
  const [status, setStatus] = useState<PipelineStatus | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async (signal?: AbortSignal) => {
    setLoading(true);
    try {
      const s = await api.get<PipelineStatus>('/api/v1/pipeline/status', { signal });
      if (signal?.aborted) return;
      setStatus(s);
      setError(null);
    } catch (err) {
      if (signal?.aborted || (err instanceof DOMException && err.name === 'AbortError')) return;
      setError(err instanceof Error ? err.message : '采集失败');
    } finally {
      if (!signal?.aborted) setLoading(false);
    }
  }, []);

  useEffect(() => {
    const ctrl = new AbortController();
    load(ctrl.signal);
    const t = window.setInterval(() => load(ctrl.signal), 5000);
    return () => {
      ctrl.abort();
      window.clearInterval(t);
    };
  }, [load]);

  const kafkaFailed =
    status !== null &&
    (status.kafka.collectionStatus === 'ERROR' ||
      !status.kafka.healthy ||
      status.kafka.partitions === null ||
      status.kafka.lag === null);

  const cards = status
    ? [
        {
          title: '1. HTTP 遥测接入',
          icon: <Radio className="w-4 h-4 text-[#305680]" />,
          warn: false,
          metrics: [
            ['接收速率', `${status.ingest.ratePerSec} dp/s`],
            ['累计接收', `${status.ingest.acceptedTotal}`],
            ['鉴权失败 / 非法报文', `${status.ingest.authFailed} / ${status.ingest.invalidPayload}`],
            ['最近接入', formatRelative(status.ingest.lastIngestAt)],
          ],
        },
        {
          title: '2. 消息队列 (Kafka)',
          icon: <GitBranch className="w-4 h-4 text-[#305680]" />,
          warn: kafkaFailed,
          errorHint: kafkaFailed ? status.kafka.errorCode || status.kafka.error || '连接或元数据采集异常' : null,
          metrics: [
            [
              '采集状态',
              kafkaFailed ? '采集失败' : '正常',
            ],
            [
              'Topic 分区数',
              !kafkaFailed && status.kafka.partitions !== null ? `${status.kafka.partitions}` : '采集失败',
            ],
            [
              '消费 Lag',
              !kafkaFailed && status.kafka.lag !== null ? `${status.kafka.lag}` : '采集失败',
            ],
            ['消费速率 / DLQ', `${status.kafka.consumeRatePerSec} dp/s / ${status.kafka.dlqSent}`],
          ],
        },
        {
          title: '3. 校验与去重',
          icon: <Filter className="w-4 h-4 text-[#305680]" />,
          warn: false,
          metrics: [
            ['重复 messageId 丢弃', `${status.dedup.duplicateDropped}`],
            ['乱序迟到样本', `${status.dedup.outOfOrderCount}`],
          ],
        },
        {
          title: '4. 滑动窗口计算',
          icon: <TrendingUp className="w-4 h-4 text-[rgb(246,103,22)]" />,
          warn: false,
          metrics: [
            ['活跃 GPU 窗口数', `${status.slidingWindow.activeWindows}`],
            ['最近单次耗时', `${status.slidingWindow.lastComputeMicros} µs`],
          ],
        },
        {
          title: '5. 告警规则引擎',
          icon: <ShieldAlert className="w-4 h-4 text-[rgb(209,39,48)]" />,
          warn: false,
          metrics: [
            ['累计创建告警', `${status.alarmEngine.created}`],
            ['指纹去重合并', `${status.alarmEngine.merged}`],
            ['自动恢复清除', `${status.alarmEngine.recovered}`],
          ],
        },
        {
          title: '6. 持久化微批落库',
          icon: <Database className="w-4 h-4 text-emerald-700" />,
          warn: status.postgres.writeFailures > 0,
          metrics: [
            ['累计写入行数', `${status.postgres.rowsWritten}`],
            ['批次次数 / 失败', `${status.postgres.batchWrites} / ${status.postgres.writeFailures}`],
            ['最近批次大小', `${status.postgres.lastBatchSize}`],
            ['最近写入耗时', `${status.postgres.lastBatchDurationMs} ms`],
          ],
        },
        {
          title: '7. 实时事件推送',
          icon: <Activity className="w-4 h-4 text-[#527dad]" />,
          warn: false,
          metrics: [
            ['在线连接数', `${status.websocket.activeConnections}`],
            ['累计推送事件', `${status.websocket.sentEvents}`],
            ['丢弃事件数', `${status.websocket.droppedEvents}`],
          ],
        },
        {
          title: '8. 通知出箱 (Outbox)',
          icon: <Activity className="w-4 h-4 text-[#305680]" />,
          warn: status.notifications.failed > 0,
          metrics: [
            ['待发送 / 处理中', `${status.notifications.pending} / ${status.notifications.processing ?? 0}`],
            ['重试中 / 已发送', `${status.notifications.retry ?? 0} / ${status.notifications.sent}`],
            ['已跳过 / 失败', `${status.notifications.skipped} / ${status.notifications.failed}`],
          ],
        },
      ]
    : [];

  return (
    <div className="space-y-4 animate-fade-in">
      <div className="tb-card p-4 flex flex-wrap items-center justify-between gap-2">
        <div>
          <h2 className="text-[16px] font-medium text-slate-800">实时流式处理链路状态（只读）</h2>
          <p className="text-[12px] text-slate-500 mt-0.5">
            指标每 5 秒从后端采集；无法获取时显式标注「采集失败」，不会回退为 0。
          </p>
        </div>
        <button
          onClick={() => load()}
          className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded border border-slate-300 bg-white text-[12px] text-slate-700 hover:bg-slate-50"
        >
          <RefreshCw className={`w-3.5 h-3.5 ${loading ? 'animate-spin' : ''}`} /> 立即刷新
        </button>
      </div>

      {error && (
        <div role="alert" className="p-3 rounded bg-red-50 border border-red-200 text-red-700 text-[13px] flex items-center justify-between gap-2">
          <span>采集失败：{error}</span>
          <button onClick={() => load()} className="px-2.5 py-1 rounded bg-white border border-red-300 text-[12px]">
            重试
          </button>
        </div>
      )}

      <div className="tb-card p-3.5 flex flex-wrap items-center justify-center gap-2 text-[12px] font-medium text-[#305680]">
        {['HTTP 接入', 'Kafka 分区保序', '去重 & 乱序过滤', '滑窗 ΔT/Δt', '告警指纹去重', '落库 / 推送 / 通知'].map((step, i, arr) => (
          <React.Fragment key={step}>
            <span className="px-3 py-1.5 rounded bg-[#305680]/[0.07] border border-[#305680]/20 whitespace-nowrap">{step}</span>
            {i < arr.length - 1 && <ArrowRight className="w-4 h-4 text-slate-400 shrink-0" />}
          </React.Fragment>
        ))}
      </div>

      {!status && loading ? (
        <div className="tb-card p-10 text-center text-slate-500 text-[13px]">正在采集链路状态...</div>
      ) : (
        <div className="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-4 gap-3.5">
          {cards.map((c) => (
            <div key={c.title} className={`tb-card p-4 space-y-3 ${c.warn ? 'border-amber-300 bg-amber-50/40' : ''}`}>
              <div className="flex items-center justify-between gap-2 text-[14px] font-medium text-slate-800 border-b border-slate-100 pb-2">
                <span className="inline-flex items-center gap-2">{c.icon} {c.title}</span>
                {c.warn && (
                  <button
                    onClick={() => load()}
                    className="px-2 py-0.5 rounded border border-amber-300 bg-white text-amber-800 text-[11px] hover:bg-amber-50"
                  >
                    重试
                  </button>
                )}
              </div>
              <div className="space-y-1.5 text-[12px]">
                {c.metrics.map(([k, v]) => (
                  <div key={k} className="flex justify-between gap-2">
                    <span className="text-slate-600">{k}</span>
                    <span className={`font-mono font-medium ${v === '采集失败' ? 'text-amber-700' : 'text-slate-800'}`}>{v}</span>
                  </div>
                ))}
                {c.errorHint && (
                  <div className="pt-1 text-[11px] text-amber-800 font-mono truncate" title={c.errorHint}>
                    异常详情：{c.errorHint}
                  </div>
                )}
              </div>
            </div>
          ))}
        </div>
      )}
    </div>
  );
};
