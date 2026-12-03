package com.gdamiens.website.supervision;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * What the background tasks did since the start (in memory, for the administration): each one's runs and failures,
 * the last run's time and duration, the last success, the last failure and its error. A task is named by a stable id
 * ({@code gtfs-watch}, {@code vehicles-network}...) that website-admin labels. Errors are the exception's class and
 * message, which name no user: tasks work on the network, never on someone's request.
 */
@Component
public class TaskJournal {

    /** Longest error message kept */
    static final int MESSAGE_LENGTH = 300;

    /**
     * @param lastStart      start of the last run
     * @param lastMillis     duration of the last finished run
     * @param running        a run has started and not finished
     * @param lastError      class and message of the last failure's error
     */
    public record TaskState(String task, long runs, long failures, Instant lastStart, Long lastMillis, boolean running,
                            Instant lastSuccess, Instant lastFailure, String lastError) {
    }

    private static final class State {
        long runs;
        long failures;
        int running;
        Instant lastStart;
        Long lastMillis;
        Instant lastSuccess;
        Instant lastFailure;
        String lastError;
    }

    private final Clock clock;

    private final Map<String, State> states = new ConcurrentHashMap<>();

    /** The run going on in this thread, marked failed by {@link #failed} when its task catches its own error */
    private final ThreadLocal<Throwable> caught = new ThreadLocal<>();

    public TaskJournal(Clock clock) {
        this.clock = clock;
    }

    /** Runs [body] as a run of [task], its exception (rethrown) a failure */
    public <T> T run(String task, Supplier<T> body) {
        Instant start = clock.instant();
        long nanos = System.nanoTime();
        update(task, state -> {
            state.running++;
            state.lastStart = start;
        });
        Throwable previous = caught.get();
        caught.remove();
        try {
            T result = body.get();
            Throwable failure = caught.get();
            finish(task, nanos, failure);
            return result;
        } catch (RuntimeException | Error e) {
            finish(task, nanos, e);
            throw e;
        } finally {
            caught.set(previous);
            if (previous == null) {
                caught.remove();
            }
        }
    }

    public void run(String task, Runnable body) {
        run(task, () -> {
            body.run();
            return null;
        });
    }

    /** The run of this thread failed with [error], which its task handled itself (logged, kept the previous data) */
    public void failed(Throwable error) {
        caught.set(error);
    }

    /** Every task run since the start, by name */
    public List<TaskState> tasks() {
        return states.entrySet().stream()
            .map(entry -> {
                State state = entry.getValue();
                synchronized (state) {
                    return new TaskState(entry.getKey(), state.runs, state.failures, state.lastStart, state.lastMillis, state.running > 0,
                        state.lastSuccess, state.lastFailure, state.lastError);
                }
            })
            .sorted(Comparator.comparing(TaskState::task))
            .toList();
    }

    private void finish(String task, long startNanos, Throwable failure) {
        long millis = Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
        Instant now = clock.instant();
        update(task, state -> {
            state.running = Math.max(0, state.running - 1);
            state.runs++;
            state.lastMillis = millis;
            if (failure == null) {
                state.lastSuccess = now;
            } else {
                state.failures++;
                state.lastFailure = now;
                state.lastError = describe(failure);
            }
        });
    }

    static String describe(Throwable error) {
        String text = error.getClass().getSimpleName() + (error.getMessage() == null ? "" : ": " + error.getMessage());
        return text.length() > MESSAGE_LENGTH ? text.substring(0, MESSAGE_LENGTH) + "…" : text;
    }

    private void update(String task, java.util.function.Consumer<State> change) {
        State state = states.computeIfAbsent(task, name -> new State());
        synchronized (state) {
            change.accept(state);
        }
    }
}
