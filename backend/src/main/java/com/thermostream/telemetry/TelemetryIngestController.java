package com.thermostream.telemetry;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.thermostream.common.ApiException;
import com.thermostream.config.AppProperties;
import com.thermostream.device.DeviceService;
import com.thermostream.pipeline.PipelineMetricsService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@RestController
@RequestMapping("/api/v1/ingest")
public class TelemetryIngestController {
    private final DeviceService deviceService;
    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper objectMapper;
    private final AppProperties props;
    private final PipelineMetricsService metrics;

    public TelemetryIngestController(DeviceService deviceService, KafkaTemplate<String, String> kafka,
                                     ObjectMapper objectMapper, AppProperties props, PipelineMetricsService metrics) {
        this.deviceService = deviceService;
        this.kafka = kafka;
        this.objectMapper = objectMapper;
        this.props = props;
        this.metrics = metrics;
    }

    public record GpuReading(
            @NotBlank @Size(max = 128) String gpuUuid,
            @NotNull @Min(0) Integer gpuIndex,
            @NotNull Double temperatureC,
            @NotNull Double powerW,
            Double memoryUsedPct,
            Integer fanRpm
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record IngestRequest(
            @NotNull UUID messageId,
            @NotBlank @Size(max = 64) String bootId,
            @NotNull @Min(0) Long sequence,
            @NotNull @Positive Long sampledAt,
            @NotEmpty @Valid List<@NotNull GpuReading> gpus
    ) {
        // Called after Bean Validation both at the HTTP boundary and on Kafka replay.
        public boolean validReadings(int gpuCount) {
            var uuids = new HashSet<String>();
            var indices = new HashSet<Integer>();
            if (bootId.indexOf(0) >= 0 || gpus.size() > gpuCount) return false;
            for (GpuReading g : gpus) {
                if (!uuids.add(g.gpuUuid()) || !indices.add(g.gpuIndex()) || g.gpuUuid().indexOf(0) >= 0
                        || g.gpuIndex() < 0 || g.gpuIndex() >= gpuCount
                        || !Double.isFinite(g.temperatureC()) || g.temperatureC() < -20 || g.temperatureC() > 150
                        || !Double.isFinite(g.powerW()) || g.powerW() < 0 || g.powerW() > 10000
                        || (g.memoryUsedPct() != null && (!Double.isFinite(g.memoryUsedPct())
                            || g.memoryUsedPct() < 0 || g.memoryUsedPct() > 100))) {
                    return false;
                }
            }
            return true;
        }
    }

    @PostMapping("/telemetry")
    public ResponseEntity<Map<String, Object>> ingest(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @Valid @RequestBody IngestRequest req
    ) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            metrics.ingestAuthFailed.incrementAndGet();
            throw ApiException.unauthorized("缺少 Bearer 设备凭据");
        }
        String token = authHeader.substring(7).trim();
        DeviceService.AuthenticatedDevice device = deviceService.authenticateByToken(token)
                .orElseThrow(() -> {
                    metrics.ingestAuthFailed.incrementAndGet();
                    return ApiException.unauthorized("设备凭据无效或已吊销");
                });

        long receivedAt = System.currentTimeMillis();
        if (req.sampledAt() > receivedAt + props.getIngest().getMaxClockSkewMs()
                || !req.validReadings(device.gpuCount())) {
            metrics.ingestInvalid.incrementAndGet();
            throw ApiException.validation("采样时间、GPU 标识、索引或遥测读数无效");
        }
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("deviceId", device.id().toString());
        envelope.put("deviceName", device.name());
        envelope.put("rackId", device.rackId() != null ? device.rackId().toString() : null);
        envelope.put("rackCode", device.rackCode());
        envelope.put("monitoringStatus", device.monitoringStatus());
        envelope.put("messageId", req.messageId());
        envelope.put("bootId", req.bootId());
        envelope.put("sequence", req.sequence());
        envelope.put("sampledAt", req.sampledAt());
        envelope.put("receivedAt", receivedAt);
        envelope.put("gpus", req.gpus());

        try {
            String payload = objectMapper.writeValueAsString(envelope);
            // Partition by deviceId so single-device streams stay ordered per Kafka partition
            kafka.send(props.getKafka().getTelemetryTopic(), device.id().toString(), payload)
                    .get(props.getIngest().getIngestBrokerAckTimeoutMs(), TimeUnit.MILLISECONDS);
            metrics.ingestAccepted.addAndGet(req.gpus().size());
            metrics.lastIngestEpochMs.set(receivedAt);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Unable to serialize telemetry envelope", ex);
        } catch (TimeoutException ex) {
            throw ApiException.brokerTimeout();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw ApiException.brokerUnavailable();
        } catch (ExecutionException | org.springframework.kafka.KafkaException
                 | org.apache.kafka.common.KafkaException ex) {
            throw ApiException.brokerUnavailable();
        }

        return ResponseEntity.accepted().body(Map.of(
                "accepted", true,
                "messageId", req.messageId(),
                "status", "ACCEPTED",
                "deviceId", device.id().toString(),
                "gpuCount", req.gpus().size(),
                "receivedAt", receivedAt
        ));
    }
}
