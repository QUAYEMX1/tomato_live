package com.tomato.live.repo;

import com.tomato.live.domain.Rider;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
public interface RiderRepository extends JpaRepository<Rider, String> {

    List<Rider> findByOnlineTrue();

    long countByOnlineTrue();

    @Query("select count(r) from Rider r where r.online = true and r.activeOrders + r.reservedOrders < r.capacity")
    long countAvailable();

    /**
     * Atomically grab a capacity slot for a pending offer. Returns 1 when the slot was
     * reserved, 0 when the rider is already full. The condition lives in the UPDATE, so
     * two concurrent dispatchers can never push a rider past capacity.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query("update Rider r set r.reservedOrders = r.reservedOrders + 1 " +
            "where r.id = :id and r.online = true and r.activeOrders + r.reservedOrders < r.capacity")
    int reserveSlot(@Param("id") String id);

    /** Offer accepted: the reservation becomes a real active order. */
    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query("update Rider r set r.reservedOrders = r.reservedOrders - 1, r.activeOrders = r.activeOrders + 1 " +
            "where r.id = :id and r.reservedOrders > 0")
    int promoteReservation(@Param("id") String id);

    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query("update Rider r set r.reservedOrders = r.reservedOrders - 1 " +
            "where r.id = :id and r.reservedOrders > 0")
    int releaseReservation(@Param("id") String id);

    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query("update Rider r set r.activeOrders = r.activeOrders - 1, r.totalDeliveries = r.totalDeliveries + 1 " +
            "where r.id = :id and r.activeOrders > 0")
    int completeOrder(@Param("id") String id);

    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query("update Rider r set r.activeOrders = r.activeOrders - 1 " +
            "where r.id = :id and r.activeOrders > 0")
    int releaseActive(@Param("id") String id);

    @Modifying(clearAutomatically = true)
    @Transactional
    @Query("update Rider r set r.online = false where r.id = :id")
    int markOffline(@Param("id") String id);
}
