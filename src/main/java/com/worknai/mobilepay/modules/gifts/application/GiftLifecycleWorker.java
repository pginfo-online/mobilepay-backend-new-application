package com.worknai.mobilepay.modules.gifts.application;

import com.worknai.mobilepay.config.GiftProperties;
import com.worknai.mobilepay.modules.gifts.domain.GiftOrder;
import com.worknai.mobilepay.modules.gifts.infrastructure.GiftStore;
import java.util.List;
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

    @Scheduled(fixedDelay = 60_000, scheduler = "taskScheduler")
    public void sweep() {
        if (!workerEnabled || !properties.enabled()) {
            return;
        }
        expireDueGifts();
        sendReminders();
    }

    public void expireDueGifts() {
        List<GiftOrder> due = store.dueForExpiry(20);
        for (GiftOrder gift : due) {
            try {
                service.expireGift(gift);
            } catch (RuntimeException ex) {
                LOG.error("Failed to expire gift id={} err={}", gift.id(), ex.getMessage());
            }
        }
    }

    public void sendReminders() {
        List<GiftOrder> due = store.dueForReminder(properties.reminderDelayHours(), 20);
        for (GiftOrder gift : due) {
            try {
                service.sendScheduledReminder(gift);
            } catch (RuntimeException ex) {
                LOG.error("Failed to send gift reminder id={} err={}", gift.id(), ex.getMessage());
            }
        }
    }
}
