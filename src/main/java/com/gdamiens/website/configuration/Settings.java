package com.gdamiens.website.configuration;

import com.gdamiens.website.exceptions.CustomException;
import com.gdamiens.website.security.RateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Settings an admin changes without a deployment: what the apps are told at start-up ({@code application.apps}), the
 * guests' share of the PRIM quotas, the budgets and the rate limits. The configuration ({@code application.*}) gives
 * their default value; a value set by an admin is kept in {@code public.setting} and put into
 * {@link ApplicationProperties} at startup and when changed, whose readers read it at each request. Changing a limit
 * forgets the rate limiting's buckets: everyone's counts start again.
 */
@Component
public class Settings {

    private static final Logger log = LoggerFactory.getLogger(Settings.class);

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Pattern VERSION = Pattern.compile("\\d{1,4}\\.\\d{1,4}\\.\\d{1,4}");

    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,23}");

    private static final int NOTICE_LENGTH = 300;

    /** What a setting is: its key, how its value is read from and put into the configuration, and checked */
    private record Definition(String key, Function<ApplicationProperties, Object> get, BiConsumer<ApplicationProperties, JsonNode> set,
                              Function<JsonNode, String> check) {
    }

    /**
     * @param value        the value in use
     * @param defaultValue the configuration's
     * @param updatedAt    when an admin set it, null when it has the configuration's value
     */
    /**
     * A change by an admin
     *
     * @param before the admin's value before, null when it was the configuration's
     * @param after  the admin's value after, null when given back to the configuration's
     */
    public record Change(Instant at, String key, JsonNode before, JsonNode after) {
    }

    /** Changes kept */
    static final Duration HISTORY = Duration.ofDays(730);

    public record Setting(String key, JsonNode value, JsonNode defaultValue, Instant updatedAt) {
    }

    private static final List<Definition> DEFINITIONS = List.of(
        new Definition("apps.min-versions", p -> p.getApps().getMinVersions(),
            (p, v) -> p.getApps().setMinVersions(stringMap(v)),
            v -> checkMap(v, NAME, text -> VERSION.matcher(text).matches() ? null : "a version is X.Y.Z")),
        new Definition("apps.disabled-features", p -> p.getApps().getDisabledFeatures(),
            (p, v) -> p.getApps().setDisabledFeatures(stringList(v)), Settings::checkNames),
        new Definition("apps.notice", p -> p.getApps().getNotice(), (p, v) -> p.getApps().setNotice(stringMap(v)),
            v -> checkMap(v, Pattern.compile("[a-z]{2}"), text -> text.length() <= NOTICE_LENGTH ? null
                : "a notice has " + NOTICE_LENGTH + " characters at most")),
        new Definition("quota.guest-share", p -> p.getQuota().getGuestShare(), (p, v) -> p.getQuota().setGuestShare(v.asDouble()),
            v -> v.isNumber() && v.asDouble() >= 0 && v.asDouble() <= 0.5 ? null : "a share from 0 to 0.5"),
        integer("budget.guest-journeys-per-day", p -> p.getBudget().getGuestJourneysPerDay(), (p, v) -> p.getBudget().setGuestJourneysPerDay(v)),
        integer("budget.guest-journeys-per-ip-per-day", p -> p.getBudget().getGuestJourneysPerIpPerDay(),
            (p, v) -> p.getBudget().setGuestJourneysPerIpPerDay(v)),
        integer("budget.user-journeys-per-day", p -> p.getBudget().getUserJourneysPerDay(), (p, v) -> p.getBudget().setUserJourneysPerDay(v)),
        integer("budget.user-journeys-per-hour", p -> p.getBudget().getUserJourneysPerHour(), (p, v) -> p.getBudget().setUserJourneysPerHour(v)),
        integer("budget.guest-tokens-per-ip-per-hour", p -> p.getBudget().getGuestTokensPerIpPerHour(),
            (p, v) -> p.getBudget().setGuestTokensPerIpPerHour(v)),
        integer("rate-limit.auth-per-minute", p -> p.getRateLimit().getAuthPerMinute(), (p, v) -> p.getRateLimit().setAuthPerMinute(v)),
        integer("rate-limit.user-per-minute", p -> p.getRateLimit().getUserPerMinute(), (p, v) -> p.getRateLimit().setUserPerMinute(v)),
        integer("rate-limit.anonymous-per-minute", p -> p.getRateLimit().getAnonymousPerMinute(),
            (p, v) -> p.getRateLimit().setAnonymousPerMinute(v)));

    private final ApplicationProperties properties;

    private final NamedParameterJdbcTemplate jdbc;

    private final RateLimiter rateLimiter;

    private final Clock clock;

    /** The configuration's values, read before any admin's */
    private final Map<String, JsonNode> defaults = new HashMap<>();

    private final Map<String, Instant> updated = new HashMap<>();

    public Settings(ApplicationProperties properties, NamedParameterJdbcTemplate jdbc, RateLimiter rateLimiter, Clock clock) {
        this.properties = properties;
        this.jdbc = jdbc;
        this.rateLimiter = rateLimiter;
        this.clock = clock;
        DEFINITIONS.forEach(definition -> defaults.put(definition.key(), JSON.valueToTree(definition.get().apply(properties))));
    }

    /** The admins' values over the configuration's, at startup */
    @EventListener(ApplicationReadyEvent.class)
    public synchronized void load() {
        try {
            jdbc.query("SELECT key, value, updated_at FROM public.setting", Map.of(), rs -> {
                Definition definition = definition(rs.getString(1));
                if (definition == null) {
                    return;
                }
                try {
                    JsonNode value = JSON.readTree(rs.getString(2));
                    if (definition.check().apply(value) == null) {
                        definition.set().accept(properties, value);
                        updated.put(definition.key(), rs.getTimestamp(3).toInstant());
                    }
                } catch (JacksonException e) {
                    log.warn("Setting {} unreadable, the configuration's kept", definition.key());
                }
            });
        } catch (DataAccessException e) {
            log.warn("Settings not read, the configuration's kept: {}", e.getMessage());
        }
    }

    public synchronized List<Setting> all() {
        List<Setting> settings = new ArrayList<>();
        for (Definition definition : DEFINITIONS) {
            settings.add(new Setting(definition.key(), JSON.valueToTree(definition.get().apply(properties)), defaults.get(definition.key()),
                updated.get(definition.key())));
        }
        return settings;
    }

    /**
     * Sets [key] to [value] now and from now on
     *
     * @throws CustomException 404 for an unknown key, 400 for a wrong value
     */
    public synchronized Setting set(String key, JsonNode value) {
        Definition definition = known(key);
        String wrong = value == null || value.isNull() ? "a value is needed" : definition.check().apply(value);
        if (wrong != null) {
            throw new CustomException("Wrong value for " + key + ": " + wrong, HttpStatus.BAD_REQUEST, "invalid_setting");
        }
        Instant now = clock.instant();
        JsonNode before = adminValue(key);
        jdbc.update("""
                INSERT INTO public.setting (key, value, updated_at) VALUES (:key, :value, :at)
                ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value, updated_at = EXCLUDED.updated_at""",
            new MapSqlParameterSource("key", key).addValue("value", JSON.writeValueAsString(value)).addValue("at", Timestamp.from(now)));
        definition.set().accept(properties, value);
        updated.put(key, now);
        changed(now, key, before, value);
        applied(key);
        return setting(definition);
    }

    /** Gives [key] the configuration's value again */
    public synchronized Setting reset(String key) {
        Definition definition = known(key);
        JsonNode before = adminValue(key);
        jdbc.update("DELETE FROM public.setting WHERE key = :key", new MapSqlParameterSource("key", key));
        if (before != null) {
            changed(clock.instant(), key, before, null);
        }
        definition.set().accept(properties, defaults.get(key));
        updated.remove(key);
        applied(key);
        return setting(definition);
    }

    /** The last [limit] changes, the latest first */
    public List<Change> history(int limit) {
        return jdbc.query("""
                SELECT changed_at, key, old_value, new_value FROM public.setting_change
                ORDER BY changed_at DESC, id DESC LIMIT :limit""",
            new MapSqlParameterSource("limit", limit),
            (rs, row) -> new Change(rs.getTimestamp(1).toInstant(), rs.getString(2), json(rs.getString(3)), json(rs.getString(4))));
    }

    private JsonNode adminValue(String key) {
        List<String> values = jdbc.queryForList("SELECT value FROM public.setting WHERE key = :key", new MapSqlParameterSource("key", key),
            String.class);
        return values.isEmpty() ? null : json(values.getFirst());
    }

    private void changed(Instant at, String key, JsonNode before, JsonNode after) {
        jdbc.update("""
                INSERT INTO public.setting_change (changed_at, key, old_value, new_value) VALUES (:at, :key, :before, :after)""",
            new MapSqlParameterSource("at", Timestamp.from(at)).addValue("key", key)
                .addValue("before", before == null ? null : JSON.writeValueAsString(before))
                .addValue("after", after == null ? null : JSON.writeValueAsString(after)));
        jdbc.update("DELETE FROM public.setting_change WHERE changed_at < :limit",
            new MapSqlParameterSource("limit", Timestamp.from(at.minus(HISTORY))));
    }

    private static JsonNode json(String text) {
        if (text == null) {
            return null;
        }
        try {
            return JSON.readTree(text);
        } catch (JacksonException e) {
            return null;
        }
    }

    private void applied(String key) {
        if (key.startsWith("budget.") || key.startsWith("rate-limit.")) {
            rateLimiter.clear();
        }
        log.info("Setting {} changed by an admin", key);
    }

    private Setting setting(Definition definition) {
        return new Setting(definition.key(), JSON.valueToTree(definition.get().apply(properties)), defaults.get(definition.key()),
            updated.get(definition.key()));
    }

    private Definition known(String key) {
        Definition definition = definition(key);
        if (definition == null) {
            throw new CustomException("Unknown setting " + key, HttpStatus.NOT_FOUND);
        }
        return definition;
    }

    private static Definition definition(String key) {
        return DEFINITIONS.stream().filter(definition -> definition.key().equals(key)).findFirst().orElse(null);
    }

    private static Definition integer(String key, Function<ApplicationProperties, Integer> get, BiConsumer<ApplicationProperties, Integer> set) {
        return new Definition(key, get::apply, (p, v) -> set.accept(p, v.asInt()),
            v -> v.isIntegralNumber() && v.asInt() >= 1 && v.asInt() <= 100_000 ? null : "a whole number from 1 to 100 000");
    }

    private static String checkMap(JsonNode value, Pattern keys, Function<String, String> checkValue) {
        if (!value.isObject() || value.size() > 20) {
            return "an object of 20 entries at most";
        }
        for (Map.Entry<String, JsonNode> entry : value.properties()) {
            if (!keys.matcher(entry.getKey()).matches()) {
                return "unexpected name " + entry.getKey();
            }
            if (!entry.getValue().isString()) {
                return "texts only";
            }
            String wrong = checkValue.apply(entry.getValue().asString());
            if (wrong != null) {
                return wrong;
            }
        }
        return null;
    }

    private static String checkNames(JsonNode value) {
        if (!value.isArray() || value.size() > 20) {
            return "a list of 20 names at most";
        }
        for (JsonNode name : value) {
            if (!name.isString() || !NAME.matcher(name.asString()).matches()) {
                return "names in lower case letters, digits and dashes";
            }
        }
        return null;
    }

    private static Map<String, String> stringMap(JsonNode value) {
        Map<String, String> map = new LinkedHashMap<>();
        value.properties().forEach(entry -> map.put(entry.getKey(), entry.getValue().asString()));
        return map;
    }

    private static List<String> stringList(JsonNode value) {
        List<String> list = new ArrayList<>();
        value.forEach(name -> list.add(name.asString()));
        return list;
    }
}
