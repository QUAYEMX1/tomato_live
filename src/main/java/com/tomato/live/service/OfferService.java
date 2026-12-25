package com.tomato.live.service;

import com.tomato.live.config.TomatoProps;
import com.tomato.live.domain.*;
import com.tomato.live.repo.OfferRepository;
import com.tomato.live.repo.OrderEventRepository;
import com.tomato.live.repo.OrderRepository;
import com.tomato.live.repo.RiderRepository;
import com.tomato.live.security.AuthPrincipal;
import com.tomato.live.service.geo.LocationStore;
import com.tomato.live.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Offers are the only place where an order gets a rider, and every state change
 * here happens under a database row lock on the order. That is what makes
 * dispatch safe under concurrency:
 *
 * <ul>
 *   <li>capacity is claimed with a conditional UPDATE (active + reserved &lt; capacity),
 *       so parallel dispatchers can never overfill one rider;</li>
 *   <li>there can only be one PENDING offer per order, and an order accepts a rider
 *       only once (order.riderId is set under the order row lock);</li>
 *   <li>a late accept finds the offer EXPIRED and is rejected without assigning.</li>
 * </ul>
 */
@Service
public class OfferService {

    private static final Logger log = LoggerFactory.getLogger(OfferService.class);

    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final OfferRepository offerRepository;
    private final OrderEventRepository eventRepository;
    private final TrackingService trackingService;
    private final OrderViewService viewService;
    private final TomatoProps props;

    public OfferService(OrderRepository orderRepository, RiderRepository riderRepository,
                        OfferRepository offerRepository, OrderEventRepository eventRepository,
                        TrackingService trackingService, OrderViewService viewService, TomatoProps props) {
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.eventRepository = eventRepository;
        this.trackingService = trackingService;
        this.viewService = viewService;
        this.props = props;
    }

    @Transactional
    public Optional<Offer> tryOffer(String orderId, LocationStore.Candidate candidate, double surge, boolean batched) {
        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null || order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
            return Optional.empty();
        }
        if (offerRepository.existsByOrderIdAndStatus(orderId, OfferStatus.PENDING)) {
            return Optional.empty();
        }
        boolean alreadyOffered = offerRepository.findByOrderId(orderId).stream()
                .anyMatch(offer -> offer.getRiderId().equals(candidate.riderId()) && offer.getStatus() == OfferStatus.ACCEPTED);
        if (alreadyOffered) {
            return Optional.empty();
        }

        // Atomic claim: 0 means the rider has no free slot (or went offline).
        if (riderRepository.reserveSlot(candidate.riderId()) == 0) {
            return Optional.empty();
        }

        Instant now = Instant.now();
        Offer offer = new Offer();
        offer.setId(Ids.offer());
        offer.setOrderId(orderId);
        offer.setRiderId(candidate.riderId());
        offer.setStatus(OfferStatus.PENDING);
        offer.setCreatedAt(now);
        offer.setExpiresAt(now.plusSeconds(props.dispatch().offerTtlSeconds()));
        offer.setDistanceMeters(round(candidate.distanceMeters()));
        offer.setSurge(surge);
        offer.setBatched(batched);
        offerRepository.save(offer);

        order.setLastOfferAt(now);
        order.setDispatchAttempts(order.getDispatchAttempts() + 1);
        order.setLastDelayReason(null);
        order.setSurge(surge);
        orderRepository.save(order);

        eventRepository.save(new OrderEvent(orderId, "OFFER_SENT", "system", null,
                "Offered to rider " + candidate.riderId() + " (" + Math.round(candidate.distanceMeters()) + " m away)"));
        log.debug("Offered order {} to rider {} ({} m)", orderId, candidate.riderId(), Math.round(candidate.distanceMeters()));
        return Optional.of(offer);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public Offer accept(String riderId, String offerId) {
        Instant now = Instant.now();
        Offer offer = offerRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND",
                        "No offer with id " + offerId));

        if (!offer.getRiderId().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "NOT_YOUR_OFFER", "This offer belongs to another rider");
        }

        Order order = orderRepository.findByIdForUpdate(offer.getOrderId())
                .orElseThrow(() -> ApiException.notFound("Order " + offer.getOrderId() + " no longer exists"));

        if (offer.getExpiresAt().isBefore(now) && (offer.getStatus() == OfferStatus.PENDING
                || offer.getStatus() == OfferStatus.EXPIRED)) {
            // Accepting after the 30 second window: the offer is dead, and the slot is
            // given back so another rider can be offered the order.
            if (offer.getStatus() == OfferStatus.PENDING) {
                offer.setStatus(OfferStatus.EXPIRED);
                riderRepository.releaseReservation(offer.getRiderId());
                order.setLastDelayReason("OFFER_TIMEOUT");
                eventRepository.save(new OrderEvent(order.getId(), "OFFER_EXPIRED", "system", null,
                        "Rider " + riderId + " accepted after the offer expired"));
            }
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED",
                    "This offer expired. The order has been re-dispatched to another rider.");
        }
        if (offer.getStatus() != OfferStatus.PENDING) {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_NOT_PENDING",
                    "This offer is already " + offer.getStatus().name().toLowerCase());
        }
        if (order.getRiderId() != null) {
            offer.setStatus(OfferStatus.CANCELLED);
            riderRepository.releaseReservation(riderId);
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED",
                    "Another rider already accepted this order");
        }
        if (order.getStatus() != OrderStatus.READY) {
            offer.setStatus(OfferStatus.CANCELLED);
            riderRepository.releaseReservation(riderId);
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_NOT_READY",
                    "Order is " + order.getStatus().name() + " and cannot be picked up now");
        }

        if (riderRepository.promoteReservation(riderId) == 0) {
            offer.setStatus(OfferStatus.CANCELLED);
            throw new ApiException(HttpStatus.CONFLICT, "RIDER_AT_CAPACITY",
                    "You are already carrying the maximum number of orders");
        }

        offer.setStatus(OfferStatus.ACCEPTED);
        order.setRiderId(riderId);
        order.setUpdatedAt(now);
        orderRepository.save(order);

        // The order is taken: every other live offer for it is withdrawn.
        for (Offer other : offerRepository.findByOrderIdAndStatus(order.getId(), OfferStatus.PENDING)) {
            if (other.getId().equals(offer.getId())) {
                continue;
            }
            other.setStatus(OfferStatus.CANCELLED);
            riderRepository.releaseReservation(other.getRiderId());
        }
        eventRepository.save(new OrderEvent(order.getId(), "RIDER_ACCEPTED", "rider", riderId,
                "Rider " + riderId + " accepted the order" + (offer.isBatched() ? " (batched route)" : "")));

        Offer accepted = offer;
        AfterCommit.run(() -> {
            trackingService.publish(order.getId(), "rider_assigned", viewService.view(order));
            trackingService.publish(order.getId(), "eta", viewService.view(order).get("eta"));
        });
        return accepted;
    }

    @Transactional(noRollbackFor = ApiException.class)
    public void reject(String riderId, String offerId) {
        Offer offer = offerRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND",
                        "No offer with id " + offerId));
        if (!offer.getRiderId().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "NOT_YOUR_OFFER", "This offer belongs to another rider");
        }
        if (offer.getStatus() != OfferStatus.PENDING) {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_NOT_PENDING",
                    "This offer is already " + offer.getStatus().name().toLowerCase());
        }
        offer.setStatus(OfferStatus.REJECTED);
        riderRepository.releaseReservation(riderId);
        orderRepository.findById(offer.getOrderId()).ifPresent(order -> {
            order.setLastDelayReason("RIDER_DECLINED");
            order.setDispatchAttempts(order.getDispatchAttempts() + 1);
            orderRepository.save(order);
            eventRepository.save(new OrderEvent(order.getId(), "OFFER_REJECTED", "rider", riderId, "Rider declined"));
        });
    }

    /**
     * Expires overdue offers and returns the orders that should be re-dispatched.
     * Runs on the dispatch scheduler, once per second.
     */
    @Transactional
    public List<String> expireDueOffers(int limit) {
        Instant now = Instant.now();
        List<Offer> due = offerRepository.findByStatusAndExpiresAtBefore(OfferStatus.PENDING, now,
                PageRequest.of(0, limit));
        List<String> redispatch = new ArrayList<>();
        for (Offer candidate : due) {
            Offer offer = offerRepository.findByIdForUpdate(candidate.getId()).orElse(null);
            if (offer == null || offer.getStatus() != OfferStatus.PENDING || offer.getExpiresAt().isAfter(now)) {
                continue;
            }
            offer.setStatus(OfferStatus.EXPIRED);
            riderRepository.releaseReservation(offer.getRiderId());
            Order order = orderRepository.findByIdForUpdate(offer.getOrderId()).orElse(null);
            if (order != null) {
                eventRepository.save(new OrderEvent(order.getId(), "OFFER_EXPIRED", "system", null,
                        "Rider " + offer.getRiderId() + " did not answer in time"));
                if (order.getRiderId() == null && order.getStatus() == OrderStatus.READY) {
                    order.setLastDelayReason("NO_ACCEPT");
                    redispatch.add(order.getId());
                }
            }
        }
        return redispatch;
    }

    /** Withdraws every live offer of an order (used when the order is cancelled). */
    @Transactional
    public void cancelForOrder(String orderId) {
        for (Offer candidate : offerRepository.findByOrderIdAndStatus(orderId, OfferStatus.PENDING)) {
            Offer offer = offerRepository.findByIdForUpdate(candidate.getId()).orElse(null);
            if (offer == null || offer.getStatus() != OfferStatus.PENDING) {
                continue;
            }
            offer.setStatus(OfferStatus.CANCELLED);
            riderRepository.releaseReservation(offer.getRiderId());
        }
    }

    @Transactional
    public void recordDispatchFailure(String orderId, String reason) {
        orderRepository.findByIdForUpdate(orderId).ifPresent(order -> {
            if (order.getStatus() == OrderStatus.READY && order.getRiderId() == null) {
                order.setLastDelayReason(reason);
                order.setLastOfferAt(Instant.now());
                orderRepository.save(order);
            }
        });
    }

    public List<Offer> pendingForRider(String riderId) {
        return offerRepository.findByRiderIdAndStatusOrderByCreatedAtAsc(riderId, OfferStatus.PENDING);
    }

    public Optional<Offer> findForRider(String riderId, String offerId) {
        return offerRepository.findById(offerId)
                .filter(offer -> offer.getRiderId().equals(riderId));
    }

    public Optional<Offer> find(String offerId) {
        return offerRepository.findById(offerId);
    }

    public Optional<Rider> rider(String riderId) {
        return riderRepository.findById(riderId);
    }

    public long pendingOfferCount() {
        return offerRepository.countByStatus(OfferStatus.PENDING);
    }

    private static double round(double value) {
        return Math.round(value * 10.0) / 10.0;
    }
}
