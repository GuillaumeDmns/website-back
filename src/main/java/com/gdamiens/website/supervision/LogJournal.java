package com.gdamiens.website.supervision;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.StackTraceElementProxy;
import ch.qos.logback.core.AppenderBase;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.TreeMap;

/**
 * The warnings and errors the server logged since the start (or since an admin cleared them), in memory, for the
 * administration: grouped by logger, message pattern (the text before its arguments are put in), exception class and
 * the first line of this application's code it went through, each group counted with its first and last time and its
 * last full message; warnings and errors per hour over the last {@link #HOURS} hours. Logs never hold what a user typed
 * nor where they are (CLAUDE.md), so neither does this.
 */
@Component
public class LogJournal {

    /** Groups kept at most: the ones seen least recently go first */
    static final int MAX_ENTRIES = 200;

    static final int HOURS = 48;

    static final int MESSAGE_LENGTH = 500;

    private static final String APP_PACKAGE = "com.gdamiens.website.";

    /**
     * @param logger    the logger's simple name ({@code TrafficService})
     * @param pattern   the message before its arguments ({@code Page log {} not read: {}})
     * @param message   the last message logged in this group, arguments put in (shortened)
     * @param exception class of the exception logged with it, null without one
     * @param where     first line of this application's code in its stack ({@code ApiQuotaStore.save:72}), null without
     */
    public record Entry(String level, String logger, String pattern, String message, String exception, String where, long count,
                        Instant first, Instant last) {
    }

    public record Hour(Instant hour, int warnings, int errors) {
    }

    /** @param since when the counts started: the start, or when they were last cleared */
    public record Logs(Instant since, List<Hour> perHour, List<Entry> entries) {
    }

    private record Key(String level, String logger, String pattern, String exception, String where) {
    }

    private final Clock clock;

    private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);

    private final TreeMap<Instant, int[]> hours = new TreeMap<>();

    private Instant since;

    private final AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
            record(event);
        }
    };

    public LogJournal(Clock clock) {
        this.clock = clock;
        this.since = clock.instant();
    }

    @PostConstruct
    void attach() {
        if (LoggerFactory.getILoggerFactory() instanceof LoggerContext context) {
            appender.setContext(context);
            appender.setName("admin-log-journal");
            appender.start();
            context.getLogger(Logger.ROOT_LOGGER_NAME).addAppender(appender);
        }
    }

    @PreDestroy
    void detach() {
        if (LoggerFactory.getILoggerFactory() instanceof LoggerContext context) {
            context.getLogger(Logger.ROOT_LOGGER_NAME).detachAppender(appender);
        }
        appender.stop();
    }

    void record(ILoggingEvent event) {
        if (!event.getLevel().isGreaterOrEqual(Level.WARN)) {
            return;
        }
        IThrowableProxy thrown = event.getThrowableProxy();
        String exception = thrown == null ? null : simpleName(thrown.getClassName());
        Key key = new Key(event.getLevel().toString(), simpleName(event.getLoggerName()), shorten(event.getMessage()), exception,
            where(thrown));
        Instant at = Instant.ofEpochMilli(event.getTimeStamp());
        String message = shorten(event.getFormattedMessage() + (thrown != null && thrown.getMessage() != null
            ? " — " + exception + ": " + thrown.getMessage() : ""));
        boolean error = event.getLevel().isGreaterOrEqual(Level.ERROR);
        synchronized (this) {
            Entry previous = entries.get(key);
            entries.put(key, new Entry(key.level(), key.logger(), key.pattern(), message, key.exception(), key.where(),
                previous == null ? 1 : previous.count() + 1, previous == null ? at : previous.first(), at));
            if (entries.size() > MAX_ENTRIES) {
                entries.remove(entries.keySet().iterator().next());
            }
            int[] hour = hours.computeIfAbsent(at.truncatedTo(ChronoUnit.HOURS), h -> new int[2]);
            hour[error ? 1 : 0]++;
            Instant oldest = clock.instant().truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(HOURS - 1));
            hours.headMap(oldest).clear();
        }
    }

    /** The groups, the last seen first */
    public synchronized Logs logs() {
        // Kept in the order they were last logged: the latest first among those of the same millisecond
        List<Entry> list = new ArrayList<>(entries.sequencedValues().reversed());
        list.sort(Comparator.comparing(Entry::last).reversed());
        List<Hour> perHour = hours.entrySet().stream().map(hour -> new Hour(hour.getKey(), hour.getValue()[0], hour.getValue()[1])).toList();
        return new Logs(since, perHour, list);
    }

    /** Forgets everything logged so far (seen by the admin) */
    public synchronized int clear() {
        int cleared = entries.size();
        entries.clear();
        hours.clear();
        since = clock.instant();
        return cleared;
    }

    /** First frame of this application in the stack of [thrown] or of its causes */
    static String where(IThrowableProxy thrown) {
        for (IThrowableProxy current = thrown; current != null; current = current.getCause()) {
            StackTraceElementProxy[] stack = current.getStackTraceElementProxyArray();
            if (stack == null) {
                continue;
            }
            for (StackTraceElementProxy frame : stack) {
                StackTraceElement element = frame.getStackTraceElement();
                if (element.getClassName().startsWith(APP_PACKAGE) && !element.getClassName().contains("$$")) {
                    return simpleName(element.getClassName()) + "." + element.getMethodName() + ":" + element.getLineNumber();
                }
            }
        }
        return null;
    }

    private static String simpleName(String className) {
        return className == null ? null : className.substring(className.lastIndexOf('.') + 1);
    }

    private static String shorten(String text) {
        if (text == null) {
            return "";
        }
        return text.length() > MESSAGE_LENGTH ? text.substring(0, MESSAGE_LENGTH) + "…" : text;
    }
}
