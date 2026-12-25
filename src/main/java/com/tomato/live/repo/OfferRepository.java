package com.tomato.live.repo;

import com.tomato.live.domain.Offer;
import com.tomato.live.domain.OfferStatus;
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

public interface OfferRepository extends JpaRepository<Offer, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Offer o where o.id = :id")
    Optional<Offer> findByIdForUpdate(@Param("id") String id);

    boolean existsByOrderIdAndStatus(String orderId, OfferStatus status);

    List<Offer> findByOrderId(String orderId);

    List<Offer> findByOrderIdInAndStatus(Collection<String> orderIds, OfferStatus status);

    List<Offer> findByOrderIdAndStatus(String orderId, OfferStatus status);

    List<Offer> findByRiderIdAndStatusOrderByCreatedAtAsc(String riderId, OfferStatus status);

    List<Offer> findByStatusAndExpiresAtBefore(OfferStatus status, Instant cutoff, Pageable pageable);

    long countByStatus(OfferStatus status);
}
