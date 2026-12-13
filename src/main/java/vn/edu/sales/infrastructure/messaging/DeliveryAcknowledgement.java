package vn.edu.sales.infrastructure.messaging;

import com.rabbitmq.client.Channel;
import java.io.IOException;

public class DeliveryAcknowledgement {
    public void acknowledge(Channel channel, long deliveryTag) throws IOException {
        channel.basicAck(deliveryTag, false);
    }
}
