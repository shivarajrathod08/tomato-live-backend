package com.tomatolive.payment.controller;

import com.tomatolive.payment.service.PaymentWebhookEventParser;
import com.tomatolive.payment.service.PaymentWebhookSignatureVerifier;
import com.tomatolive.shared.exception.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/payments")
public class PaymentWebhookController {

    private static final String STRIPE_SIGNATURE_HEADER = "Stripe-Signature";

    private final PaymentWebhookSignatureVerifier signatureVerifier;
    private final PaymentWebhookEventParser eventParser;

    public PaymentWebhookController(
            PaymentWebhookSignatureVerifier signatureVerifier,
            PaymentWebhookEventParser eventParser) {
        this.signatureVerifier = signatureVerifier;
        this.eventParser = eventParser;
    }

    @PostMapping("/webhook")
    public void handleWebhook(
            @RequestBody(required = false) byte[] rawBody,
            HttpServletRequest request) {
        byte[] payload = rawBody == null ? new byte[0] : rawBody;
        signatureVerifier.verify(payload, extractSingleSignatureHeader(request));
        eventParser.parse(payload);
        throw new ApiException(
                HttpStatus.NOT_IMPLEMENTED,
                "WEBHOOK_PROCESSING_NOT_IMPLEMENTED",
                "Webhook processing is not implemented yet.");
    }

    private String extractSingleSignatureHeader(HttpServletRequest request) {
        List<String> headers = Collections.list(request.getHeaders(STRIPE_SIGNATURE_HEADER));
        if (headers.isEmpty()) {
            return null;
        }
        if (headers.size() > 1) {
            return "";
        }
        return headers.getFirst();
    }
}
