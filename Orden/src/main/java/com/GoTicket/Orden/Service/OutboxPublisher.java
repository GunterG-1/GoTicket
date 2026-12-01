package com.GoTicket.Orden.Service;

import java.time.LocalDateTime;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.GoTicket.Orden.Messaging.OrderCreatedEvent;
import com.GoTicket.Orden.Model.OutboxEvent;
import com.GoTicket.Orden.Repository.OutboxEventRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.PutRecordRequest;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.PublishRequest;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class OutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final OutboxEventRepository repository;
    private final SnsClient snsClient;
    private final KinesisClient kinesisClient;
    private final ObjectMapper objectMapper;

    @Value("${goticket.aws.sns.topic-arn}")
    private String topicArn;

    @Value("${goticket.aws.kinesis.stream-name:}")
    private String kinesisStreamName;

    @Scheduled(fixedDelayString = "${goticket.outbox.poll-ms:2000}")
    @Transactional
    public void publishPending() {
        var pendingEvents = kinesisStreamName.isBlank()
                ? repository.findTop50ByPublishedFalseOrderByCreatedAtAsc()
                : repository.findTop50ByPublishedFalseOrKinesisPublishedFalseOrderByCreatedAtAsc();
        pendingEvents.forEach(this::publish);
    }

    private void publish(OutboxEvent event) {
        try {
            OrderCreatedEvent payload = objectMapper.readValue(event.getPayload(), OrderCreatedEvent.class);
            String message = objectMapper.writeValueAsString(payload);

            if (!event.isPublished()) {
                try {
                    snsClient.publish(PublishRequest.builder()
                            .topicArn(topicArn)
                            .message(message)
                            .messageAttributes(Map.of(
                                    "eventType", software.amazon.awssdk.services.sns.model.MessageAttributeValue.builder()
                                            .dataType("String").stringValue("orden.creada").build()))
                            .build());
                    event.setPublished(true);
                    event.setPublishedAt(LocalDateTime.now());
                } catch (Exception exception) {
                    event.setAttempts(event.getAttempts() + 1);
                    log.warn("No se pudo publicar el evento {} en SNS; se reintentará", event.getId(), exception);
                }
            }

            if (!kinesisStreamName.isBlank() && !event.isKinesisPublished()) {
                try {
                    byte[] record = objectMapper.writeValueAsBytes(Map.of(
                            "eventId", event.getId(),
                            "eventType", "orden.creada",
                            "occurredAt", event.getCreatedAt().toString(),
                            "payload", payload));
                    String partitionKey = payload.idOrden() == null
                            ? event.getId().toString()
                            : payload.idOrden().toString();
                    kinesisClient.putRecord(PutRecordRequest.builder()
                            .streamName(kinesisStreamName)
                            .partitionKey(partitionKey)
                            .data(SdkBytes.fromByteArray(record))
                            .build());
                    event.setKinesisPublished(true);
                    event.setKinesisPublishedAt(LocalDateTime.now());
                } catch (Exception exception) {
                    event.setAttempts(event.getAttempts() + 1);
                    log.warn("No se pudo publicar el evento {} en Kinesis; se reintentará", event.getId(), exception);
                }
            }
        } catch (Exception exception) {
            event.setAttempts(event.getAttempts() + 1);
            log.error("No se pudo preparar el evento {} para su publicación", event.getId(), exception);
        }
        repository.save(event);
    }
}
