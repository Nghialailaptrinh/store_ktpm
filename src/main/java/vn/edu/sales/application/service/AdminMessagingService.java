package vn.edu.sales.application.service;

import vn.edu.sales.application.port.out.MessagingOperationsPort;

import java.util.List;

public class AdminMessagingService {
    private final MessagingOperationsPort messaging;

    public AdminMessagingService(MessagingOperationsPort messaging) {
        this.messaging = messaging;
    }

    public MessagingOperationsPort.MessagingTelemetrySnapshot status() {
        return messaging.snapshot();
    }

    public List<MessagingOperationsPort.DlqMessageView> inspectDlq(String name, int limit) {
        return messaging.inspectDlq(name, limit);
    }

    public MessagingOperationsPort.RedriveResult redriveDlq(String name, Integer maxMessages) {
        int limit = maxMessages == null ? 20 : maxMessages;
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("maxMessages must be between 1 and 100");
        }
        return messaging.redriveDlq(name, limit);
    }
}
