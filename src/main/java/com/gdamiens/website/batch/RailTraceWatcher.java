package com.gdamiens.website.batch;

import com.gdamiens.website.service.RailTraceService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * Imports IDFM's traces of the rail network when a new version is published or a new day begins: checked a few minutes
 * after the start, then every 6 hours (IDFM updates them a few times a year, when a line opens or changes)
 */
@Component
public class RailTraceWatcher {

    private final RailTraceService railTraceService;

    public RailTraceWatcher(RailTraceService railTraceService) {
        this.railTraceService = railTraceService;
    }

    /** On a thread of its own ({@link GtfsUpdateWatcher#importNewVersion}): it may wait for a GTFS import to end */
    @Scheduled(initialDelay = 3, fixedRate = 360, timeUnit = TimeUnit.MINUTES)
    public void importNewVersion() {
        railTraceService.importNewVersion();
    }
}
