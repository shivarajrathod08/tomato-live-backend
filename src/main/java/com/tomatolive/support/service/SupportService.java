package com.tomatolive.support.service;

import com.tomatolive.auth.security.AuthenticatedPrincipal;
import com.tomatolive.customer.repository.CustomerRepository;
import com.tomatolive.order.service.EtaCalculator;
import com.tomatolive.order.service.EtaCalculator.EtaEstimate;
import com.tomatolive.shared.exception.ApiException;
import com.tomatolive.support.dto.SupportAskRequest;
import com.tomatolive.support.dto.SupportAskResponse;
import com.tomatolive.support.repository.SupportFacts.DispatchSupportFacts;
import com.tomatolive.support.repository.SupportFacts.OrderSupportFacts;
import com.tomatolive.support.repository.SupportFacts.RiderSupportFacts;
import com.tomatolive.support.repository.SupportQueryRepository;
import com.tomatolive.support.service.DelayClassifier.DelayClassification;
import com.tomatolive.support.tools.OrderSupportTools;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SupportService {

    private final CustomerRepository customerRepository;
    private final SupportQueryRepository supportQueryRepository;
    private final DelayClassifier delayClassifier;
    private final EtaCalculator etaCalculator;
    private final SupportAiClient supportAiClient;
    private final Clock clock;

    public SupportService(
            CustomerRepository customerRepository,
            SupportQueryRepository supportQueryRepository,
            DelayClassifier delayClassifier,
            EtaCalculator etaCalculator,
            SupportAiClient supportAiClient,
            Clock clock) {
        this.customerRepository = customerRepository;
        this.supportQueryRepository = supportQueryRepository;
        this.delayClassifier = delayClassifier;
        this.etaCalculator = etaCalculator;
        this.supportAiClient = supportAiClient;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public SupportAskResponse ask(AuthenticatedPrincipal principal, SupportAskRequest request) {
        UUID customerId = customerRepository.findIdByUserId(principal.userId())
                .orElseThrow(this::forbidden);
        OrderSupportFacts order = supportQueryRepository.findOrderSupportFacts(request.orderId())
                .orElseThrow(this::orderNotFound);
        if (!order.customerId().equals(customerId)) {
            throw forbidden();
        }

        RiderSupportFacts rider = supportQueryRepository.findRiderSupportFacts(order.orderId());
        DispatchSupportFacts dispatch = supportQueryRepository.findDispatchSupportFacts(order.orderId());
        Instant now = clock.instant();
        DelayClassification classification = delayClassifier.classify(order, rider, dispatch, now);
        EtaEstimate eta = etaCalculator.calculate(
                order.status(),
                rider.riderAssigned() ? rider.riderId() : null,
                rider.latitude(),
                rider.longitude(),
                rider.locationUpdatedAt(),
                order.restaurantLatitude(),
                order.restaurantLongitude(),
                order.deliveryLatitude(),
                order.deliveryLongitude(),
                now);
        OrderSupportTools tools = new OrderSupportTools(order, rider, dispatch, classification, eta, now);

        String answer = supportAiClient.answer(request.question().trim(), tools);
        return new SupportAskResponse(
                order.orderId(),
                answer,
                classification.reason(),
                classification.evidence(),
                eta.available(),
                eta.etaMinutes());
    }

    private ApiException forbidden() {
        return new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied.");
    }

    private ApiException orderNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found.");
    }
}
