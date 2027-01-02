package com.gdamiens.website.service;

import com.gdamiens.website.controller.object.v2.LineDetail;
import com.gdamiens.website.controller.object.v2.LineSummary;
import com.gdamiens.website.controller.object.v2.MapVehicle;
import com.gdamiens.website.controller.object.v2.MapVehicles;
import com.gdamiens.website.model.TransportMode;
import com.gdamiens.website.utils.TtlCache;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The vehicles of a part of the map, every line together, from the whole network's snapshot only
 * ({@link NetworkVehicleFeed}: one PRIM request a minute however many people look at however many lines; a line it lacks
 * is not asked alone, its quota would go in an hour).
 * <p>
 * Only the lines crossing the part asked for are worked on, once per snapshot for everyone: what it costs follows what
 * is looked at, not the network's 650 lines. The first time, a line's branches and schedule are read from the database
 * (up to a second for a large one): a few lines at a time ({@link #LOADERS}), an answer never waiting for them longer
 * than {@link #PATIENCE} but saying it isn't complete.
 */
@Service
public class MapVehicleService {

    private static final Logger log = LoggerFactory.getLogger(MapVehicleService.class);

    /** Lines worked on at once, for all the callers: of the database's 10 connections */
    private static final int LOADERS = 3;

    private static final Duration PATIENCE = Duration.ofMillis(1200);

    /** When to ask again while lines are still being placed or the network's first answer is on its way */
    private static final Duration SOON = Duration.ofSeconds(3);

    /**
     * The network's first answer not there by then (read within a few seconds of being asked for): PRIM is down or its
     * quota used up, asked again {@link #LATER} only
     */
    private static final Duration EXPECTED = Duration.ofSeconds(20);

    private static final Duration LATER = Duration.ofSeconds(30);

    /** When to ask again on a server that doesn't read the network's vehicles */
    private static final Duration OFF = Duration.ofMinutes(5);

    /**
     * What the vehicles' times are counted from, for all of them whichever snapshot their line was last placed from: a
     * line still being placed is given as it was
     */
    private static final Instant ZERO = Instant.ofEpochSecond(Instant.now().getEpochSecond());

    private final NetworkService networkService;

    private final VehicleService vehicleService;

    private final NetworkVehicleFeed networkFeed;

    private final VehiclePacing pacing;

    private final Clock clock;

    private final ExecutorService loaders = Executors.newFixedThreadPool(LOADERS, Thread.ofPlatform().daemon().name("map-vehicles-", 0).factory());

    private final TtlCache<String, Optional<VehicleTracks>> tracks = new TtlCache<>(Duration.ofHours(6), 2000);

    /** The last vehicles of each line, and those of the snapshot being worked on */
    private final Map<String, Placed> placed = new ConcurrentHashMap<>();

    private final Map<String, CompletableFuture<Placed>> placing = new ConcurrentHashMap<>();

    /** Since when the network's answer is missing while asked for, null when it is there; and when it was last seen missing */
    private volatile Instant missingSince;

    private volatile Instant missingAt;

    /** @param snapshot when the network was read */
    private record Placed(Instant snapshot, List<Located> vehicles) {
    }

    /** A vehicle with the box its path is in */
    private record Located(MapVehicle vehicle, Box box) {
    }

    /** A part of the map, in degrees */
    public record Box(double minLat, double minLon, double maxLat, double maxLon) {

        boolean touches(Box other) {
            return minLat <= other.maxLat && other.minLat <= maxLat && minLon <= other.maxLon && other.minLon <= maxLon;
        }
    }

    public MapVehicleService(NetworkService networkService, VehicleService vehicleService, NetworkVehicleFeed networkFeed,
                             VehiclePacing pacing, Clock clock) {
        this.networkService = networkService;
        this.vehicleService = vehicleService;
        this.networkFeed = networkFeed;
        this.pacing = pacing;
        this.clock = clock;
    }

    @PreDestroy
    void stop() {
        loaders.shutdownNow();
    }

    /** Lines have other branches: their vehicles are placed again at the next snapshot */
    @EventListener(GtfsImportedEvent.class)
    public void onGtfsImported() {
        tracks.invalidateAll();
        placed.clear();
    }

    /** The vehicles of the lines of [modes] whose way of the next minutes goes through [box] */
    public MapVehicles getVehicles(Box box, Set<TransportMode> modes) {
        pacing.watchNetwork();
        Instant snapshot = networkFeed.usableAt().orElse(null);
        if (snapshot == null) {
            Instant now = clock.instant();
            Instant last = missingAt;
            if (missingSince == null || last == null || last.isBefore(now.minus(VehiclePacing.WATCHED))) {
                // Nobody asked for a while, the network wasn't read: a new wait
                missingSince = now;
            }
            missingAt = now;
            return new MapVehicles(clock.instant(), !networkFeed.enabled(), List.of(), List.of());
        }
        missingSince = null;
        Instant now = clock.instant();
        placed.values().removeIf(last -> last.snapshot().isBefore(now.minus(NetworkVehicleFeed.MAX_AGE)));

        List<LineSummary> lines = networkService.getLinesInBox(box.minLat(), box.minLon(), box.maxLat(), box.maxLon()).stream()
            .filter(line -> modes.contains(line.mode())).toList();
        List<CompletableFuture<Placed>> working = lines.stream().map(LineSummary::id).filter(id -> !upToDate(id, snapshot)).map(this::place).toList();
        boolean complete = await(working);

        List<LineSummary> shown = new ArrayList<>();
        List<MapVehicle> vehicles = new ArrayList<>();
        for (LineSummary line : lines) {
            Placed last = placed.get(line.id());
            List<MapVehicle> inside = last == null ? List.of()
                : last.vehicles().stream().filter(located -> located.box().touches(box)).map(Located::vehicle).toList();
            if (!inside.isEmpty()) {
                shown.add(line);
                vehicles.addAll(inside);
            }
        }
        return new MapVehicles(ZERO, complete, shown, vehicles);
    }

    /** How long {@link #getVehicles} are the latest */
    public Duration freshFor(MapVehicles vehicles) {
        if (!networkFeed.enabled()) {
            return OFF;
        }
        Instant missing = missingSince;
        if (missing != null && missing.isBefore(clock.instant().minus(EXPECTED))) {
            return LATER;
        }
        // Due already: about to be read
        return vehicles.complete() ? networkFeed.freshFor().orElse(EXPECTED) : SOON;
    }

    private boolean upToDate(String lineId, Instant snapshot) {
        Placed last = placed.get(lineId);
        return last != null && !last.snapshot().isBefore(snapshot);
    }

    private CompletableFuture<Placed> place(String lineId) {
        return placing.computeIfAbsent(lineId, id -> CompletableFuture.supplyAsync(() -> {
            try {
                return load(id);
            } catch (RuntimeException e) {
                log.warn("Vehicles of line {} not placed on the map: {}", id, e.getMessage());
                throw e;
            } finally {
                placing.remove(id);
            }
        }, loaders));
    }

    private Placed load(String lineId) {
        VehicleService.NetworkVehicles vehicles = vehicleService.getNetworkVehicles(lineId).orElse(null);
        Placed result;
        if (vehicles == null) {
            // Not in the snapshot: no real time, or none now
            result = new Placed(networkFeed.usableAt().orElse(clock.instant()), List.of());
        } else {
            VehicleTracks line = tracks.get(lineId, id -> networkService.getLineDetail(id).map(MapVehicleService::tracksOf)).orElse(null);
            result = new Placed(vehicles.snapshot(), line == null ? List.of() : vehicles.vehicles().stream()
                .map(vehicle -> line.track(vehicle, lineId, vehicles.placedAt(), ZERO))
                .filter(Objects::nonNull)
                .map(vehicle -> new Located(vehicle, boxOf(vehicle.path())))
                .toList());
        }
        placed.put(lineId, result);
        return result;
    }

    private static VehicleTracks tracksOf(LineDetail detail) {
        return new VehicleTracks(detail);
    }

    private static Box boxOf(String path) {
        double minLat = Double.MAX_VALUE;
        double minLon = Double.MAX_VALUE;
        double maxLat = -Double.MAX_VALUE;
        double maxLon = -Double.MAX_VALUE;
        for (double[] point : VehicleTracks.decode(path)) {
            minLon = Math.min(minLon, point[0]);
            maxLon = Math.max(maxLon, point[0]);
            minLat = Math.min(minLat, point[1]);
            maxLat = Math.max(maxLat, point[1]);
        }
        return new Box(minLat, minLon, maxLat, maxLon);
    }

    /** Waits for them {@link #PATIENCE} at most; whether they all came (one that failed won't come sooner) */
    private static boolean await(List<CompletableFuture<Placed>> working) {
        if (working.isEmpty()) {
            return true;
        }
        try {
            CompletableFuture.allOf(working.toArray(CompletableFuture[]::new)).get(PATIENCE.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException e) {
            return working.stream().allMatch(CompletableFuture::isDone);
        }
    }
}
