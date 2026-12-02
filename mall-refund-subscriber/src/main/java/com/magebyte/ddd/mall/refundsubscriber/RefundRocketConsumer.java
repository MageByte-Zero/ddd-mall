package com.magebyte.ddd.mall.refundsubscriber;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.remoting.protocol.heartbeat.MessageModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Component;

@Component
@DependsOn("flywayInitializer")
class RefundRocketConsumer {
    private static final Logger log = LoggerFactory.getLogger(RefundRocketConsumer.class);
    private final DefaultMQPushConsumer consumer;
    private final RefundSubscriptionHandler handler;
    private final String topic;

    RefundRocketConsumer(RefundSubscriptionHandler handler,
                         @Value("${rocketmq.name-server:127.0.0.1:9876}") String nameserver,
                         @Value("${ddd.refund.events-topic:order-refund-events}") String topic,
                         @Value("${ddd.refund.consumer-group:}") String group,
                         @Value("${ddd.refund.max-reconsume-times:3}") int maxRetries) {
        this.handler = handler;
        this.topic = topic;
        consumer = new DefaultMQPushConsumer(group.isBlank() ? handler.role().key : group);
        consumer.setNamesrvAddr(nameserver);
        consumer.setMessageModel(MessageModel.CLUSTERING);
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        consumer.setMaxReconsumeTimes(maxRetries);
        consumer.setConsumeMessageBatchMaxSize(1);
        consumer.registerMessageListener((MessageListenerConcurrently) (messages, context) -> {
            for (var message : messages) {
                try {
                    handler.record(message.getKeys(), new String(message.getBody(), StandardCharsets.UTF_8));
                    log.info("Refund subscription committed role={} eventId={} msgId={} retry={}", handler.role(),
                            message.getKeys(), message.getMsgId(), message.getReconsumeTimes());
                } catch (RuntimeException unavailable) {
                    log.warn("Refund subscription failed role={} eventId={} msgId={} retry={} cause={}", handler.role(),
                            message.getKeys(), message.getMsgId(), message.getReconsumeTimes(), unavailable.getClass().getSimpleName());
                    return ConsumeConcurrentlyStatus.RECONSUME_LATER;
                }
            }
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        });
    }

    @PostConstruct
    void start() throws MQClientException {
        consumer.subscribe(topic, RefundCompletedV1.TYPE);
        consumer.start();
    }

    @PreDestroy
    void shutdown() {
        consumer.shutdown();
    }
}
