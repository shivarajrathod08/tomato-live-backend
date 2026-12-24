package com.tomatolive.payment.controller;

import com.tomatolive.payment.dto.VerifiedPaymentEvent;
import com.tomatolive.payment.service.PaymentWebhookEventParser;
import com.tomatolive.payment.service.PaymentWebhookProcessingService;
import com.tomatolive.payment.service.PaymentWebhookSignatureVerifier;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/payments")
public class PaymentWebhookController {

    private static final String STRIPE_SIGNATURE_HEADER = "Stripe-Signature";
    private static final String EVALUATOR_SIGNATURE_HEADER = "X-Signature";

    private final PaymentWebhookSignatureVerifier signatureVerifier;
    private final PaymentWebhookEventParser eventParser;
    private final PaymentWebhookProcessingService processingService;

    public PaymentWebhookController(
            PaymentWebhookSignatureVerifier signatureVerifier,
            PaymentWebhookEventParser eventParser,
            PaymentWebhookProcessingService processingService) {
        this.signatureVerifier = signatureVerifier;
        this.eventParser = eventParser;
        this.processingService = processingService;
    }

    @PostMapping("/webhook")
    public void handleWebhook(
            @RequestBody(required = false) byte[] rawBody,
            HttpServletRequest request) {
        byte[] payload = rawBody == null ? new byte[0] : rawBody;
        signatureVerifier.verify(payload, extractSingleSignatureHeader(request));
        VerifiedPaymentEvent event = eventParser.parse(payload);
        processingService.process(event, payload);
    }

    private String extractSingleSignatureHeader(HttpServletRequest request) {
        List<String> evaluatorHeaders = Collections.list(request.getHeaders(EVALUATOR_SIGNATURE_HEADER));
        List<String> stripeHeaders = Collections.list(request.getHeaders(STRIPE_SIGNATURE_HEADER));
        if (evaluatorHeaders.isEmpty() && stripeHeaders.isEmpty()) {
            return null;
        }
        if (!evaluatorHeaders.isEmpty() && !stripeHeaders.isEmpty()) {
            return "";
        }
        List<String> selected = evaluatorHeaders.isEmpty() ? stripeHeaders : evaluatorHeaders;
        if (selected.size() > 1) {
            return "";
        }
        return selected.getFirst();
    }
}
