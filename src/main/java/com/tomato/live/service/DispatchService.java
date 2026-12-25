package com.tomato.live.service;

import com.tomato.live.config.TomatoProps;
import com.tomato.live.domain.Offer;
import com.tomato.live.domain.Order;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.Rider;
import com.tomato.live.repo.OfferRepository;
import com.tomato.live.repo.OrderRepository;
import com.tomato.live.repo.RiderRepository;
import com.tomato.live.service.geo.LocationStore;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The asynchronous dispatch worker. HTTP never talks to this class synchronously:
 * a READY order is put on an in-process queue and worker threads do the matching.
 *
 * <p>Ordering: higher surge orders first, then FIFO. That is the surge-aware part -
 * when demand exceeds supply, the orders that customers are paying a premium for
 * are matched first.
 */
@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final OfferRepository offerRepository;
    private final LocationStore locationStore;
    private final OfferService offerService;
    private final TomatoProps props;

    private final PriorityBlockingQueue<Task> queue = new PriorityBlockingQueue<>(8192,
            Comparator.comparingDouble(Task::surge).reversed().thenComparingLong(Task::sequence));
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final List<Thread> workers = new ArrayList<>();

    private record Task(String orderId, double surge, long sequence) {
    }

    private record Scored(LocationStore.Candidate candidate, double score, boolean batched) {
    }

    public DispatchService(OrderRepository orderRepository, RiderRepository riderRepository,
                           OfferRepository offerRepository, LocationStore locationStore,
                           OfferService offerService, TomatoProps props) {
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.locationStore = locationStore;
        this.offerService = offerService;
        this.props = props;
    }

    @PostConstruct
    public void start() {
        running.set(true);
        int count = Math.max(1, props.dispatch().workers());
        for (int i = 0; i < count; i++) {
            Thread worker = new Thread(this::loop, "dispatch-worker-" + i);
            worker.setDaemon(true);
            worker.start();
            workers.add(worker);
        }
        log.info("Dispatch worker started with {} threads", count);
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        workers.forEach(Thread::interrupt);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        reconcile();
    }

    /** Queue an order for dispatch. Duplicate enqueues for the same order are ignored. */
    public void enqueue(String orderId, double surge) {
        if (orderId == null || !inFlight.add(orderId)) {
            return;
        }
        if (!queue.offer(new Task(orderId, surge, sequence.incrementAndGet()))) {
            inFlight.remove(orderId);
            log.warn("Dispatch queue is full, dropping order {}", orderId);
        }
    }

    private void loop() {
        while (running.get()) {
            Task task;
            try {
                task = queue.poll(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
            if (task == null) {
                continue;
            }
            try {
                dispatchOne(task.orderId());
            } catch (Exception ex) {
                log.warn("Dispatch failed for order {}", task.orderId(), ex);
            } finally {
                inFlight.remove(task.orderId());
            }
        }
    }

    void dispatchOne(String orderId) {
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null || order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
            return;
        }
        if (offerRepository.existsByOrderIdAndStatus(orderId, com.tomato.live.domain.OfferStatus.PENDING)) {
            return;
        }

        double surge = Math.max(currentSurge(), order.getSurge());
        long offlineMillis = props.dispatch().offlineAfterSeconds() * 1000L;
        List<LocationStore.Candidate> nearby = locationStore.nearest(
                order.getPickupLat(), order.getPickupLng(),
                props.dispatch().radiusMeters(), 60, offlineMillis);
        if (nearby.isEmpty()) {
            offerService.recordDispatchFailure(orderId, "NO_RIDER_IN_RANGE");
            return;
        }

        Set<String> tried = new HashSet<>();
        for (Offer offer : offerRepository.findByOrderId(orderId)) {
            tried.add(offer.getRiderId());
        }

        List<String> candidateIds = nearby.stream()
                .map(LocationStore.Candidate::riderId)
                .filter(id -> !tried.contains(id))
                .toList();
        if (candidateIds.isEmpty()) {
            offerService.recordDispatchFailure(orderId, "NO_AVAILABLE_RIDER");
            return;
        }

        Map<String, Rider> riders = new HashMap<>();
        for (Rider rider : riderRepository.findAllById(candidateIds)) {
            riders.put(rider.getId(), rider);
        }

        // What each nearby rider is already carrying, used for the batching bonus.
        Map<String, List<Order>> carrying = new HashMap<>();
        if (!riders.isEmpty()) {
            for (Order active : orderRepository.findByRiderIdInAndStatusIn(riders.keySet(),
                    List.of(OrderStatus.READY, OrderStatus.PICKED_UP))) {
                carrying.computeIfAbsent(active.getRiderId(), key -> new ArrayList<>()).add(active);
            }
        }

        List<Scored> scored = new ArrayList<>();
        for (LocationStore.Candidate candidate : nearby) {
            if (tried.contains(candidate.riderId())) {
                continue;
            }
            Rider rider = riders.get(candidate.riderId());
            if (rider == null || !rider.isOnline() || !rider.hasFreeSlot()) {
                continue;
            }
            boolean batched = false;
            for (Order other : carrying.getOrDefault(candidate.riderId(), List.of())) {
                double pickupGap = LocationStore.distanceMeters(
                        other.getPickupLat(), other.getPickupLng(), order.getPickupLat(), order.getPickupLng());
                if (pickupGap <= props.dispatch().batchRadiusMeters()) {
                    batched = true;
                    break;
                }
            }
            double score = candidate.distanceMeters() - (batched ? props.dispatch().batchRadiusMeters() * 0.75 : 0);
            scored.add(new Scored(candidate, score, batched));
        }
        scored.sort(Comparator.comparingDouble(Scored::score));

        int attempts = 0;
        for (Scored candidate : scored) {
            if (attempts++ >= props.dispatch().maxCandidates()) {
                break;
            }
            Optional<Offer> offer = offerService.tryOffer(orderId, candidate.candidate(), surge, candidate.batched());
            if (offer.isPresent()) {
                return;
            }
        }
        offerService.recordDispatchFailure(orderId, scored.isEmpty() ? "NO_AVAILABLE_RIDER" : "NO_ACCEPT");
    }

    /**
     * Surge multiplier from the live demand/supply ratio: 1.0 when riders are free,
     * up to 2.0 when every rider is busy.
     */
    public double currentSurge() {
        long waiting = orderRepository.countWaiting(OrderStatus.READY);
        if (waiting == 0) {
            return 1.0;
        }
        long available = riderRepository.countAvailable();
        if (available == 0) {
            return 2.0;
        }
        double ratio = (double) waiting / available;
        return Math.round(Math.min(2.0, 1.0 + 0.25 * ratio) * 100) / 100.0;
    }

    /** Re-queues READY orders that lost their offer (timeout, restart, cancelled offer). */
    @Scheduled(fixedDelay = 2000)
    public void reconcile() {
        List<Order> waiting = orderRepository.findWaiting(OrderStatus.READY, PageRequest.of(0, 300));
        if (waiting.isEmpty()) {
            return;
        }
        List<String> ids = waiting.stream().map(Order::getId).toList();
        Set<String> offered = new HashSet<>();
        for (Offer offer : offerRepository.findByOrderIdInAndStatus(ids, com.tomato.live.domain.OfferStatus.PENDING)) {
            offered.add(offer.getOrderId());
        }
        double surge = currentSurge();
        Instant now = Instant.now();
        for (Order order : waiting) {
            if (order.getRiderId() != null || offered.contains(order.getId())) {
                continue;
            }
            if (order.getLastOfferAt() != null) {
                long backoffMillis = Math.min(30_000L, 2_000L * Math.max(1, order.getDispatchAttempts()));
                if (order.getLastOfferAt().plusMillis(backoffMillis).isAfter(now)) {
                    continue;
                }
            }
            enqueue(order.getId(), Math.max(surge, order.getSurge()));
        }
    }

    /** The 30 second offer window: expired offers are released and the order re-queued. */
    @Scheduled(fixedDelay = 1000)
    public void expireOffers() {
        List<String> orderIds = offerService.expireDueOffers(200);
        if (orderIds.isEmpty()) {
            return;
        }
        double surge = currentSurge();
        for (String orderId : orderIds) {
            enqueue(orderId, surge);
        }
    }

    /** A rider with no ping for 60 seconds is offline and gets no new offers. */
    @Transactional
    @Scheduled(fixedDelay = 5000)
    public void markSilentRidersOffline() {
        long offlineMillis = props.dispatch().offlineAfterSeconds() * 1000L;
        for (Rider rider : riderRepository.findByOnlineTrue()) {
            if (!locationStore.isFresh(rider.getId(), offlineMillis)) {
                riderRepository.markOffline(rider.getId());
                log.info("Rider {} went offline (no location ping)", rider.getId());
            }
        }
    }

    public Map<String, Object> insights() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("surge", currentSurge());
        out.put("ready_waiting", orderRepository.countWaiting(OrderStatus.READY));
        out.put("available_riders", riderRepository.countAvailable());
        out.put("online_riders", riderRepository.countByOnlineTrue());
        out.put("pending_offers", offerService.pendingOfferCount());
        out.put("queue_depth", queue.size());
        out.put("offer_ttl_seconds", props.dispatch().offerTtlSeconds());
        out.put("dispatch_radius_meters", props.dispatch().radiusMeters());
        out.put("riders_with_location", locationStore.size());
        return out;
    }

    public int queueDepth() {
        return queue.size();
    }
}
