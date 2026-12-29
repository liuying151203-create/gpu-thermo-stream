package com.thermostream.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.springframework.boot.autoconfigure.kafka.DefaultKafkaProducerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

import java.util.Map;

@Configuration
public class KafkaConfig {
    private final AppProperties props;

    public KafkaConfig(AppProperties props) {
        this.props = props;
    }

    @Bean
    public DefaultKafkaProducerFactoryCustomizer reliableProducer() {
        return factory -> factory.updateConfigs(Map.of(
                ProducerConfig.ACKS_CONFIG, "all",
                ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true));
    }

    @Bean
    public DefaultErrorHandler batchErrorHandler() {
        // A failed transaction or DLQ publication must never be recovered by skipping offsets.
        DefaultErrorHandler handler = new DefaultErrorHandler(new FixedBackOff(1000, FixedBackOff.UNLIMITED_ATTEMPTS));
        handler.setClassifications(Map.of(Exception.class, true), true);
        handler.setAckAfterHandle(false);
        return handler;
    }

    @Bean
    public NewTopic telemetryTopic() {
        return TopicBuilder.name(props.getKafka().getTelemetryTopic())
                .partitions(props.getKafka().getPartitions())
                .replicas(1)
                .build();
    }

    @Bean
    public NewTopic telemetryDlqTopic() {
        return TopicBuilder.name(props.getKafka().getDlqTopic())
                .partitions(3)
                .replicas(1)
                .build();
    }
}
