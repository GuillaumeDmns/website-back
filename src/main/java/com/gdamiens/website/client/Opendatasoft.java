package com.gdamiens.website.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Optional;

/**
 * What IDFM's datasets on Opendatasoft say of themselves (their public metadata)
 */
final class Opendatasoft {

    private static final Logger log = LoggerFactory.getLogger(Opendatasoft.class);

    private Opendatasoft() {
    }

    /**
     * Version of a dataset: when Opendatasoft last processed its data ({@code data_processed}, else {@code modified})
     *
     * @param dataset the dataset's metadata ({@code /catalog/datasets/<id>})
     * @return empty when the metadata don't say
     */
    static Optional<Instant> dataDate(JsonNode dataset) {
        JsonNode metas = dataset == null ? null : dataset.path("metas").path("default");
        if (metas == null) {
            return Optional.empty();
        }
        String date = metas.path("data_processed").asString(metas.path("modified").asString(null));
        try {
            return Optional.ofNullable(date).map(Instant::parse);
        } catch (DateTimeParseException e) {
            log.warn("Dataset date not understood: {}", date);
            return Optional.empty();
        }
    }
}
