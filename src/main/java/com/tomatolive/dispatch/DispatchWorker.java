package com.tomatolive.dispatch;

import com.tomatolive.orders.OrderService;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class DispatchWorker {

    private final StringRedisTemplate redisTemplate;
    private final DispatchService dispatchService;
    private final DispatchRepository dispatchRepository;

    public DispatchWorker(
        StringRedisTemplate redisTemplate,
        DispatchService dispatchService,
        DispatchRepository dispatchRepository
    ) {
        this.redisTemplate = redisTemplate;
        this.dispatchService = dispatchService;
        this.dispatchRepository = dispatchRepository;
    }

    @Scheduled(fixedDelay = 200)
    public void processDispatchQueue() {
        while (true) {
            String rawOrderId = redisTemplate.opsForList().rightPop(OrderService.DISPATCH_QUEUE_KEY);
            if (rawOrderId == null) {
                break;
            }
            try {
                dispatchService.dispatchOrder(UUID.fromString(rawOrderId));
            } catch (Exception ignored) {
            }
        }
    }

    @Scheduled(fixedDelay = 1000)
    public void handleExpiredOffersAndRetries() {
        List<UUID> expiredOrderIds = dispatchRepository.expireTimedOutOffers();
        Set<UUID> ordersToRequeue = new HashSet<>(expiredOrderIds);

        ordersToRequeue.addAll(dispatchRepository.findUnassignedReadyOrdersWithoutOffer());

        for (UUID orderId : ordersToRequeue) {
            redisTemplate.opsForList().leftPush(OrderService.DISPATCH_QUEUE_KEY, orderId.toString());
        }
    }
}