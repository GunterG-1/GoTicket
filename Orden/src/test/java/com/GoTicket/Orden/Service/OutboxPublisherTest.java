package com.GoTicket.Orden.Service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import com.GoTicket.Orden.Messaging.OrderCreatedEvent;
import com.GoTicket.Orden.Model.OutboxEvent;
import com.GoTicket.Orden.Repository.OutboxEventRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.PutRecordRequest;
import software.amazon.awssdk.services.kinesis.model.PutRecordResponse;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.PublishRequest;

@ExtendWith(MockitoExtension.class)
class OutboxPublisherTest {
    @Mock private OutboxEventRepository repository;
    @Mock private SnsClient snsClient;
    @Mock private KinesisClient kinesisClient;

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private OutboxPublisher publisher;
    private OutboxEvent event;

    @BeforeEach
    void setUp() throws Exception {
        publisher = new OutboxPublisher(repository, snsClient, kinesisClient, objectMapper);
        ReflectionTestUtils.setField(publisher, "topicArn", "arn:aws:sns:us-east-1:123456789012:test");
        ReflectionTestUtils.setField(publisher, "kinesisStreamName", "goticket-event-stream");
        OrderCreatedEvent payload = new OrderCreatedEvent(
                42L, 7L, 9L, 1, BigDecimal.TEN, "General", null, null, null);
        event = new OutboxEvent(1L, "ORDEN_CREADA", objectMapper.writeValueAsString(payload),
                false, 0, LocalDateTime.now(), null, false, null);
    }

    @Test
    void publicaEnSnsYKinesisYMarcaCadaDestinoPorSeparado() {
        doReturn(List.of(event)).when(repository)
                .findTop50ByPublishedFalseOrKinesisPublishedFalseOrderByCreatedAtAsc();

        publisher.publishPending();

        assertTrue(event.isPublished());
        assertTrue(event.isKinesisPublished());
        verify(snsClient).publish(any(PublishRequest.class));
        verify(kinesisClient).putRecord(any(PutRecordRequest.class));
        verify(repository).save(event);
    }

    @Test
    void reintentaKinesisSinVolverAPublicarEnSns() {
        doReturn(List.of(event)).when(repository)
                .findTop50ByPublishedFalseOrKinesisPublishedFalseOrderByCreatedAtAsc();
        org.mockito.Mockito.when(kinesisClient.putRecord(any(PutRecordRequest.class)))
                .thenThrow(SdkException.builder().message("Kinesis no disponible").build())
                .thenReturn(PutRecordResponse.builder().build());

        publisher.publishPending();

        assertTrue(event.isPublished());
        assertFalse(event.isKinesisPublished());

        publisher.publishPending();

        assertTrue(event.isKinesisPublished());
        verify(snsClient, times(1)).publish(any(PublishRequest.class));
        verify(kinesisClient, times(2)).putRecord(any(PutRecordRequest.class));
    }

    @Test
    void noIntentaKinesisCuandoNoSeConfiguraElStream() {
        ReflectionTestUtils.setField(publisher, "kinesisStreamName", "");
        doReturn(List.of(event)).when(repository).findTop50ByPublishedFalseOrderByCreatedAtAsc();

        publisher.publishPending();

        assertTrue(event.isPublished());
        assertFalse(event.isKinesisPublished());
        verifyNoInteractions(kinesisClient);
    }
}
