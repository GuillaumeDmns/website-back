package com.gdamiens.website.service;

import com.gdamiens.website.controller.object.v2.LineDetail;
import com.gdamiens.website.controller.object.v2.StopRef;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * One name per terminus: the real time names a destination its own way ("Paris Saint-Lazare", "La Défense (Grande
 * Arche)", "Gallieni (Parc de Bagnolet)"), the GTFS, the lines' pages and the search another ("Gare Saint-Lazare",
 * "La Défense", "Gallieni"). A destination is given the name of the line's stop area whose name has the same words,
 * what is in brackets, small words and words that don't tell a station ("gare", "Paris") aside; its own name when no
 * stop area or several have them.
 */
final class DestinationNames {

    /** Words that don't tell a station apart */
    private static final Set<String> LEFT_ASIDE = Set.of("de", "du", "des", "la", "le", "les", "d", "l", "et", "a", "au", "aux", "sur",
        "en", "gare", "paris", "station");

    private DestinationNames() {
    }

    /** The line's stop area names by their words, but words two names share */
    static Map<String, String> of(LineDetail detail) {
        Map<String, String> byKey = new HashMap<>();
        Set<String> shared = new java.util.HashSet<>();
        detail.directions().forEach(direction -> direction.branches().forEach(branch -> {
            for (StopRef stop : branch.stops()) {
                String key = key(stop.name());
                String before = key.isEmpty() ? null : byKey.putIfAbsent(key, stop.name());
                if (before != null && !before.equals(stop.name())) {
                    shared.add(key);
                }
            }
        }));
        byKey.keySet().removeAll(shared);
        return byKey;
    }

    /** [destination] as the line's stop area of the same words is named ([names]: {@link #of}), else as it is */
    static String named(String destination, Map<String, String> names) {
        if (destination == null || names.isEmpty()) {
            return destination;
        }
        String name = names.get(key(destination));
        return name != null ? name : destination;
    }

    /** The words telling the station, sorted */
    static String key(String name) {
        String plain = SearchService.normalize(name.replaceAll("\\([^)]*\\)", " "));
        return Arrays.stream(plain.split("[^a-z0-9]+"))
            .filter(word -> !word.isEmpty() && !LEFT_ASIDE.contains(word))
            .map(word -> word.equals("st") ? "saint" : word)
            .collect(Collectors.toCollection(TreeSet::new))
            .stream()
            .collect(Collectors.joining(" "));
    }
}
