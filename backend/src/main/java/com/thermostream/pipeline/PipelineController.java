package com.thermostream.pipeline;

import com.thermostream.config.AppProperties;
import com.thermostream.ws.StreamWebSocketHandler;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.ListConsumerGroupOffsetsResult;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/v1/pipeline")
public class PipelineController {
    private static final Logger log = LoggerFactory.getLogger(PipelineController.class);

    private final PipelineMetricsService metrics;
    private final StreamWebSocketHandler ws;
    private final JdbcTemplate jdbc;
    private final AppProperties props;
    private final String bootstrapServers;
    private final String consumerGroup;

    private final Object adminLock = new Object();
    private AdminClient adminClient;

    private record KafkaSnapshot(
            Integer partitions,
            Long lag,
            boolean healthy,
            Long lastSuccessfulAt,
            String collectionStatus,
            String errorCode,
            String error
    ) {
    }

    private volatile KafkaSnapshot cachedSnapshot = new KafkaSnapshot(
            null, null, false, null, "ERROR", "INITIALIZING", "采集失败"
    );

    public PipelineController(PipelineMetricsService metrics, StreamWebSocketHandler ws, JdbcTemplate jdbc,
                              AppProperties props,
                              @Value("${spring.kafka.bootstrap-servers}") String bootstrapServers,
                              @Value("${spring.kafka.consumer.group-id}") String consumerGroup) {
        this.metrics = metrics;
        this.ws = ws;
        this.jdbc = jdbc;
        this.props = props;
        this.bootstrapServers = bootstrapServers;
        this.consumerGroup = consumerGroup;
    }

    @Scheduled(fixedDelay = 1000, initialDelay = 0)
    public void refreshKafkaSnapshot() {
        String topic = props.getKafka().getTelemetryTopic();
        Long prevSuccessAt = cachedSnapshot.lastSuccessfulAt();
        try {
            AdminClient admin = getOrCreateAdminClient();
            var topicDesc = admin.describeTopics(List.of(topic))
                    .allTopicNames().get(2, TimeUnit.SECONDS);
            var topicInfo = topicDesc.get(topic);
            int partitions = topicInfo.partitions().size();

            ListConsumerGroupOffsetsResult offsetsRes = admin.listConsumerGroupOffsets(consumerGroup);
            Map<TopicPartition, OffsetAndMetadata> committed =
                    offsetsRes.partitionsToOffsetAndMetadata().get(2, TimeUnit.SECONDS);

            Map<TopicPartition, OffsetSpec> latestReq = new LinkedHashMap<>();
            topicInfo.partitions().forEach(pi ->
                    latestReq.put(new TopicPartition(topic, pi.partition()), OffsetSpec.latest()));
            var latestOffsets = admin.listOffsets(latestReq).all().get(2, TimeUnit.SECONDS);

            long lag = 0;
            for (var entry : latestOffsets.entrySet()) {
                long end = entry.getValue().offset();
                OffsetAndMetadata om = committed.get(entry.getKey());
                long cur = om != null ? om.offset() : 0;
                if (end > cur) lag += (end - cur);
            }

            long now = System.currentTimeMillis();
            cachedSnapshot = new KafkaSnapshot(partitions, lag, true, now, "OK", null, null);
        } catch (Exception ex) {
            log.debug("Kafka status collection failed: {}", ex.getMessage());
            String code = ex.getCause() != null ? ex.getCause().getClass().getSimpleName() : ex.getClass().getSimpleName();
            cachedSnapshot = new KafkaSnapshot(null, null, false, prevSuccessAt, "ERROR", code, "采集失败");
            if (ex instanceof IllegalStateException || ex.getCause() instanceof IllegalStateException) {
                resetAdminClient();
            }
        }
    }

    private AdminClient getOrCreateAdminClient() {
        synchronized (adminLock) {
            if (adminClient == null) {
                Properties p = new Properties();
                p.put("bootstrap.servers", bootstrapServers);
                p.put("request.timeout.ms", "2000");
                p.put("default.api.timeout.ms", "2500");
                adminClient = AdminClient.create(p);
            }
            return adminClient;
        }
    }

    private void resetAdminClient() {
        synchronized (adminLock) {
            if (adminClient != null) {
                try {
                    adminClient.close(Duration.ofSeconds(1));
                } catch (Exception ignored) {
                }
                adminClient = null;
            }
        }
    }

    @PreDestroy
    public void destroy() {
        resetAdminClient();
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        KafkaSnapshot snap = cachedSnapshot;

        Map<String, Object> kafkaStatus = new LinkedHashMap<>();
        kafkaStatus.put("topic", props.getKafka().getTelemetryTopic());
        kafkaStatus.put("dlqTopic", props.getKafka().getDlqTopic());
        kafkaStatus.put("consumedTotal", metrics.kafkaConsumed.get());
        kafkaStatus.put("consumeRatePerSec", metrics.getConsumeRatePerSec());
        kafkaStatus.put("dlqSent", metrics.kafkaDlqSent.get());
        kafkaStatus.put("partitions", snap.partitions());
        kafkaStatus.put("lag", snap.lag());
        kafkaStatus.put("healthy", snap.healthy());
        kafkaStatus.put("lastSuccessfulAt", snap.lastSuccessfulAt());
        kafkaStatus.put("collectionStatus", snap.collectionStatus());
        kafkaStatus.put("errorCode", snap.errorCode());
        if (snap.error() != null) {
            kafkaStatus.put("error", snap.error());
        }

        Map<String, Object> outboxStats = queryOutboxStats();

        Map<String, Object> ingestMap = new LinkedHashMap<>();
        ingestMap.put("acceptedTotal", metrics.ingestAccepted.get());
        ingestMap.put("ratePerSec", metrics.getIngestRatePerSec());
        ingestMap.put("authFailed", metrics.ingestAuthFailed.get());
        ingestMap.put("invalidPayload", metrics.ingestInvalid.get());
        ingestMap.put("lastIngestAt", metrics.lastIngestEpochMs.get() > 0 ? metrics.lastIngestEpochMs.get() : null);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("collectedAt", System.currentTimeMillis());
        res.put("ingest", ingestMap);
        res.put("kafka", kafkaStatus);
        res.put("dedup", Map.of(
                "duplicateDropped", metrics.dedupDropped.get(),
                "outOfOrderCount", metrics.outOfOrderCount.get()
        ));
        res.put("slidingWindow", Map.of(
                "activeWindows", metrics.activeWindowCount.get(),
                "lastComputeMicros", metrics.lastSlopeComputeMicros.get()
        ));
        res.put("alarmEngine", Map.of(
                "created", metrics.alarmsCreated.get(),
                "merged", metrics.alarmsMerged.get(),
                "recovered", metrics.alarmsRecovered.get()
        ));
        res.put("postgres", Map.of(
                "batchWrites", metrics.dbBatchWrites.get(),
                "rowsWritten", metrics.dbRowsWritten.get(),
                "writeFailures", metrics.dbWriteFailures.get(),
                "lastBatchSize", metrics.lastBatchSize.get(),
                "lastBatchDurationMs", metrics.lastBatchDurationMs.get()
        ));
        res.put("websocket", Map.of(
                "activeConnections", ws.getActiveConnections(),
                "sentEvents", ws.getSentEvents(),
                "droppedEvents", ws.getDroppedEvents()
        ));
        res.put("notifications", outboxStats);
        return res;
    }

    private Map<String, Object> queryOutboxStats() {
        return jdbc.queryForMap("""
                SELECT
                    COUNT(*) FILTER (WHERE status = 'PENDING') AS pending,
                    COUNT(*) FILTER (WHERE status = 'PROCESSING') AS processing,
                    COUNT(*) FILTER (WHERE status = 'RETRY') AS retry,
                    COUNT(*) FILTER (WHERE status = 'SENT') AS sent,
                    COUNT(*) FILTER (WHERE status = 'FAILED') AS failed,
                    COUNT(*) FILTER (WHERE status = 'SKIPPED') AS skipped
                FROM notification_outbox
                """);
    }
}
