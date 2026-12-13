package vn.edu.sales.infrastructure.messaging;

import java.util.concurrent.TimeUnit;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

/** Both templates enable mandatory routing and publisher returns. */
final class ConfirmedPublisher {
    private ConfirmedPublisher() {}

    static void send(RabbitTemplate template, long timeoutMs, String exchange, String routingKey,
                     byte[] body, MessageProperties properties) throws Exception {
        CorrelationData delivery = new CorrelationData();
        template.send(exchange, routingKey, new Message(body, properties), delivery);
        var confirm = delivery.getFuture().get(timeoutMs, TimeUnit.MILLISECONDS);
        if (!confirm.isAck() || delivery.getReturned() != null) {
            throw new IllegalStateException("Unconfirmed or unroutable delivery to " + routingKey);
        }
    }
}
