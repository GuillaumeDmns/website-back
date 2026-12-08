package com.gdamiens.website.controller.object.v2;

import java.time.Instant;
import java.util.List;

/**
 * A disruption (IDFM traffic info, or an elevator out of order).
 *
 * @param title    short title ({@code Métro 13 : Métro en panne - Trains stationnent})
 * @param message  plain text details, paragraphs separated by blank lines
 * @param cause    IDFM's cause ({@code TRAVAUX}, {@code PERTURBATION}, {@code INFORMATION}; {@code liftFailure} for an
 *                 elevator)
 * @param start    start of the current (or next, when not active) application period
 * @param end      end of that period
 * @param active   false for an upcoming disruption
 * @param lineIds  IDFM line ids of the impacted lines, empty for a stop-only disruption (elevator, stop not served...)
 * @param sections parts of lines impacted, when the disruption says
 * @param here     on a stop area's disruptions only (null elsewhere): true when it touches that stop area (cited at its
 *                 quays, an elevator there, its line's whole length, or a section of its line holding it), false for a
 *                 disruption of one of its lines elsewhere (works at the other end of the RER E): the apps fold those
 */
public record Disruption(String id, Severity severity, Category category, String title, String message, String cause,
                         Instant start, Instant end, boolean active, Instant updatedAt, List<String> lineIds, List<Section> sections,
                         Boolean here) {

    /** This disruption as listed on a stop area's page, [here] there or not */
    public Disruption at(boolean here) {
        return new Disruption(id, severity, category, title, message, cause, start, end, active, updatedAt, lineIds, sections, here);
    }

    public enum Severity { INFO, DISRUPTED, BLOCKING }

    public enum Category { TRAFFIC, WORKS, ELEVATOR }

    /**
     * Part of a line between two stop areas ({@code IDFM:71264}), named as in the GTFS
     */
    public record Section(String lineId, String fromId, String fromName, String toId, String toName) {
    }
}
