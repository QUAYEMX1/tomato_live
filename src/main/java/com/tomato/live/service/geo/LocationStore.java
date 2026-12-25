package com.tomato.live.service.geo;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The live rider location store.
 *
 * <p>This is the "Redis GEO or similar" layer: an in-memory geo index that is
 * optimised for writes (a ping is an O(1) map update, no database round trip) and
 * for nearest-rider lookups (only the grid cells around the restaurant are scanned,
 * instead of every online rider). Locations are ephemeral by design - a rider that
 * stops pinging for 60 seconds is considered offline, and the next ping re-seeds it.
 *
 * <p>Grid: the world is cut into 0.01 degree cells (~1.1 km). A rider id lives in
 * exactly one cell; a search walks the rings of cells that cover the radius.
 */
@Component
public class LocationStore {

    public static final double CELL_DEGREES = 0.01;
    private static final double METERS_PER_DEGREE_LAT = 111_320.0;

    public record Candidate(String riderId, double lat, double lng, double distanceMeters, long updatedAtMillis) {
    }

    private static final class Entry {
        final String riderId;
        double lat;
        double lng;
        Double heading;
        long updatedAt;
        Long cell;

        Entry(String riderId) {
            this.riderId = riderId;
        }
    }

    private final Map<String, Entry> riders = new ConcurrentHashMap<>();
    private final Map<Long, Set<String>> grid = new ConcurrentHashMap<>();

    /** Upsert a ping. O(1): no scan, and the cell index is only touched when the cell changes. */
    public void update(String riderId, double lat, double lng, Double heading) {
        if (lat < -90 || lat > 90 || lng < -180 || lng > 180) {
            throw new IllegalArgumentException("Coordinates out of range");
        }
        Entry entry = riders.computeIfAbsent(riderId, Entry::new);
        synchronized (entry) {
            long newCell = cellKey(lat, lng);
            if (entry.cell != null && entry.cell != newCell) {
                Set<String> old = grid.get(entry.cell);
                if (old != null) {
                    old.remove(riderId);
                }
            }
            entry.lat = lat;
            entry.lng = lng;
            entry.heading = heading;
            entry.updatedAt = System.currentTimeMillis();
            entry.cell = newCell;
            grid.computeIfAbsent(newCell, key -> ConcurrentHashMap.newKeySet()).add(riderId);
        }
    }

    public Optional<Candidate> get(String riderId) {
        Entry entry = riders.get(riderId);
        if (entry == null) {
            return Optional.empty();
        }
        synchronized (entry) {
            return Optional.of(new Candidate(riderId, entry.lat, entry.lng, 0, entry.updatedAt));
        }
    }

    public boolean isFresh(String riderId, long maxAgeMillis) {
        Entry entry = riders.get(riderId);
        return entry != null && !isStale(entry.updatedAt, maxAgeMillis);
    }

    /** Nearest riders inside {@code radiusMeters}, freshest pings only, sorted by distance. */
    public List<Candidate> nearest(double lat, double lng, double radiusMeters, int limit, long maxAgeMillis) {
        int latCell = (int) Math.floor(lat / CELL_DEGREES);
        int lngCell = (int) Math.floor(lng / CELL_DEGREES);
        int maxRing = (int) Math.ceil(radiusMeters / (CELL_DEGREES * METERS_PER_DEGREE_LAT));
        long now = System.currentTimeMillis();

        Set<String> seen = new HashSet<>();
        List<Candidate> found = new ArrayList<>();
        for (int ring = 0; ring <= maxRing; ring++) {
            for (int dy = -ring; dy <= ring; dy++) {
                for (int dx = -ring; dx <= ring; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) != ring) {
                        continue;
                    }
                    Set<String> ids = grid.get(cellKeyRaw(latCell + dy, lngCell + dx));
                    if (ids == null) {
                        continue;
                    }
                    for (String riderId : ids) {
                        if (!seen.add(riderId)) {
                            continue;
                        }
                        Entry entry = riders.get(riderId);
                        if (entry == null) {
                            continue;
                        }
                        double riderLat;
                        double riderLng;
                        long updatedAt;
                        synchronized (entry) {
                            riderLat = entry.lat;
                            riderLng = entry.lng;
                            updatedAt = entry.updatedAt;
                        }
                        if (isStale(updatedAt, maxAgeMillis)) {
                            continue;
                        }
                        double distance = distanceMeters(lat, lng, riderLat, riderLng);
                        if (distance <= radiusMeters) {
                            found.add(new Candidate(riderId, riderLat, riderLng, distance, updatedAt));
                        }
                    }
                }
            }
        }
        found.sort(Comparator.comparingDouble(Candidate::distanceMeters));
        return found.size() <= limit ? found : found.subList(0, limit);
    }

    public void remove(String riderId) {
        Entry entry = riders.remove(riderId);
        if (entry == null) {
            return;
        }
        synchronized (entry) {
            if (entry.cell != null) {
                Set<String> ids = grid.get(entry.cell);
                if (ids != null) {
                    ids.remove(riderId);
                }
            }
        }
    }

    public int size() {
        return riders.size();
    }

    private static boolean isStale(long updatedAt, long maxAgeMillis) {
        return System.currentTimeMillis() - updatedAt > maxAgeMillis;
    }

    private static long cellKey(double lat, double lng) {
        return cellKeyRaw((int) Math.floor(lat / CELL_DEGREES), (int) Math.floor(lng / CELL_DEGREES));
    }

    private static long cellKeyRaw(int latCell, int lngCell) {
        return ((long) latCell << 32) ^ (lngCell & 0xffffffffL);
    }

    /** Haversine distance in metres. */
    public static double distanceMeters(double lat1, double lng1, double lat2, double lng2) {
        double earthRadius = 6_371_000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * earthRadius * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }
}
