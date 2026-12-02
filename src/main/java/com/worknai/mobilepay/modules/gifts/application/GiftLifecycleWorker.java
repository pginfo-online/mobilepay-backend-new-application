package com.worknai.mobilepay.modules.gifts.application;

import com.worknai.mobilepay.config.GiftProperties;
import com.worknai.mobilepay.modules.gifts.infrastructure.GiftStore;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class GiftLifecycleWorker {
    private static final Logger LOG = LoggerFactory.getLogger(GiftLifecycleWorker.class);
    private final GiftStore store;
    private final GiftService service;
    private final GiftProperties properties;
    private final boolean workerEnabled;

    public GiftLifecycleWorker(GiftStore store, GiftService service, GiftProperties properties,
                               @Value("${mobilepay.worker.enabled:true}") boolean workerEnabled) {
        this.store = store;
        this.service = service;
        this.properties = properties;
        this.workerEnabled = workerEnabled;
    }

    @Scheduled(fixedDelayString = "${mobilepay.gifts.sweep-interval-ms:5000}", scheduler = "taskScheduler")
    public void sweep() {
        if (!workerEnabled || !properties.enabled()) {
            return;
        }
        expireDueGifts();
        sendReminders();
    }

    public void expireDueGifts() {
        List<UUID> due = store.dueForExpiry(100);
        for (UUID gift : due) {
            try {
                service.expireGift(gift);
            } catch (RuntimeException ex) {
                LOG.error("Failed to expire gift id={} errorType={}", gift, ex.getClass().getSimpleName());
            }
        }
    }

    public void sendReminders() {
        List<UUID> due = store.dueForReminder(properties.reminderDelayHours(), 100);
        for (UUID gift : due) {
            try {
                service.sendScheduledReminder(gift);
            } catch (RuntimeException ex) {
                LOG.error("Failed to send gift reminder id={} errorType={}", gift, ex.getClass().getSimpleName());
            }
        }
    }
}
