package com.gdamiens.website.service;

/**
 * Published once the paths of the metro, RER, train, tram and cable car lines were drawn again from new rail traces
 * (outside a GTFS import, which publishes {@link GtfsImportedEvent}): caches of these paths must be dropped
 */
public record GuidedPathsBuiltEvent() {
}
