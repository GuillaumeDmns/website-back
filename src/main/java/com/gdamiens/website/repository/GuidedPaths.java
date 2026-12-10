package com.gdamiens.website.repository;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.Set;

/**
 * What a map draws of the metro, RER, train, tram, cable car and funicular lines ({@code line_paths} but the buses):
 * IDFM's traces of the rail network where they fit, the lines sharing a stretch side by side, else the line's GTFS
 * shapes merged ({@code gtfs/guided_paths.sql}, which says how)
 */
public final class GuidedPaths {

    private static final String SCRIPT = "gtfs/guided_paths.sql";

    /** The current GTFS, and the one being imported */
    private static final Set<String> SCHEMAS = Set.of("gtfs", "gtfs_new");

    private GuidedPaths() {
    }

    /**
     * Draws the lines of [schema] again from the rail traces and its shapes, in [connection]'s transaction (not in
     * auto-commit: the script keeps a temporary table until the transaction ends)
     */
    public static void build(Connection connection, String schema) {
        if (!SCHEMAS.contains(schema)) {
            throw new IllegalArgumentException("Not a GTFS schema: " + schema);
        }
        String script;
        try (InputStream input = new ClassPathResource(SCRIPT).getInputStream()) {
            script = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        ScriptUtils.executeSqlScript(connection, new ByteArrayResource(script.replace("{schema}", schema).getBytes(StandardCharsets.UTF_8), SCRIPT));
    }
}
