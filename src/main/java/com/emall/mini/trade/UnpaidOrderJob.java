package com.emall.mini.trade;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class UnpaidOrderJob {

    private final UnpaidOrderCloser closer;

    public UnpaidOrderJob(UnpaidOrderCloser closer) {
        this.closer = closer;
    }

    @Scheduled(fixedDelay = 30000)
    public void closeExpired() {
        closer.closeExpired();
    }
}
