package com.tomato.live.repo;

import com.tomato.live.domain.OrderEvent;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface OrderEventRepository extends JpaRepository<OrderEvent, Long> {

    List<OrderEvent> findTop50ByOrderIdOrderByCreatedAtAsc(String orderId);
}
