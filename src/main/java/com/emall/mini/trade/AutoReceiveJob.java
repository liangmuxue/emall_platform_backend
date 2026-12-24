package com.emall.mini.trade;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class AutoReceiveJob {

    private final AutoReceiveService autoReceive;

    public AutoReceiveJob(AutoReceiveService autoReceive) {
        this.autoReceive = autoReceive;
    }

    @Scheduled(fixedDelay = 600000, initialDelay = 20000)
    public void confirmDue() {
        autoReceive.confirmDue();
    }
}
