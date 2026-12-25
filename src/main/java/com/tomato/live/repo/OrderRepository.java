package com.tomato.live.repo;

import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface OrderRepository extends JpaRepository<Order, String> {

    Optional<Order> findByIdempotencyKey(String idempotencyKey);

    /** Row lock: the only way an order can get a rider, so two riders can never win the same order. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Order o where o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") String id);

    @Query("select o from Order o where o.status = :status and o.riderId is null order by o.createdAt asc")
    List<Order> findWaiting(@Param("status") OrderStatus status, Pageable pageable);

    List<Order> findByRiderIdAndStatusIn(String riderId, Collection<OrderStatus> statuses);

    List<Order> findByRiderIdInAndStatusIn(Collection<String> riderIds, Collection<OrderStatus> statuses);

    List<Order> findByCustomerIdOrderByCreatedAtDesc(String customerId);

    @Query("select count(o) from Order o where o.status = :status and o.riderId is null")
    long countWaiting(@Param("status") OrderStatus status);

    @Query("select o from Order o where o.status in :statuses and o.createdAt < :cutoff order by o.createdAt asc")
    List<Order> findOlderThan(@Param("statuses") Collection<OrderStatus> statuses,
                              @Param("cutoff") Instant cutoff,
                              Pageable pageable);
}
