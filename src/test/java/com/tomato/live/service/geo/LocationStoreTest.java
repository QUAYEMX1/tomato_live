package com.tomato.live.service.geo;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class LocationStoreTest {

    @Test
    void upsertAndNearestAreOrderedByDistance() {
        LocationStore store = new LocationStore();
        store.update("far", 12.9716, 77.6046, null);   // ~1.1 km east
        store.update("near", 12.9716, 77.5951, null);  // ~55 m east
        store.update("mid", 12.9716, 77.5960, null);   // ~150 m east

        List<LocationStore.Candidate> found = store.nearest(12.9716, 77.5946, 5000, 10, 60_000);

        assertThat(found).extracting(LocationStore.Candidate::riderId).containsExactly("near", "mid", "far");
        assertThat(found.get(0).distanceMeters()).isLessThan(found.get(1).distanceMeters());
    }

    @Test
    void radiusFilterAndLimitAreRespected() {
        LocationStore store = new LocationStore();
        store.update("in", 12.9716, 77.5946, null);
        store.update("out", 13.1000, 77.5946, null); // ~14 km north

        List<LocationStore.Candidate> found = store.nearest(12.9716, 77.5946, 1000, 10, 60_000);
        assertThat(found).hasSize(1);
        assertThat(found.get(0).riderId()).isEqualTo("in");

        store.update("in2", 12.9717, 77.5947, null);
        assertThat(store.nearest(12.9716, 77.5946, 5000, 1, 60_000)).hasSize(1);
    }

    @Test
    void staleRidersAreNotReturnedAndMoveBetweenCells() {
        LocationStore store = new LocationStore();
        store.update("r1", 12.9716, 77.5946, null);
        assertThat(store.nearest(12.9716, 77.5946, 1000, 5, 60_000)).hasSize(1);
        assertThat(store.nearest(12.9716, 77.5946, 1000, 5, -1)).isEmpty();

        // moving across a 0.01 degree cell boundary must not duplicate the rider
        store.update("r1", 12.9950, 77.6050, null);
        store.update("r1", 13.0010, 77.6150, null);
        List<LocationStore.Candidate> found = store.nearest(13.0010, 77.6150, 500, 10, 60_000);
        assertThat(found).hasSize(1);
        assertThat(store.size()).isEqualTo(1);
        assertThat(store.nearest(12.9716, 77.5946, 500, 10, 60_000)).isEmpty();
    }

    @Test
    void distanceIsSane() {
        double d = LocationStore.distanceMeters(12.9716, 77.5946, 12.9716, 77.6046);
        assertThat(d).isBetween(1000.0, 1200.0);
    }
}
