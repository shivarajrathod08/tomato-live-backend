package com.tomatolive.payment.controller;

import com.tomatolive.payment.service.PaymentWebhookSignatureVerifier;
import com.tomatolive.shared.exception.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/payments")
public class PaymentWebhookController {

    private static final String STRIPE_SIGNATURE_HEADER = "Stripe-Signature";

    private final PaymentWebhookSignatureVerifier signatureVerifier;

    public PaymentWebhookController(PaymentWebhookSignatureVerifier signatureVerifier) {
        this.signatureVerifier = signatureVerifier;
    }

    @PostMapping("/webhook")
    public void handleWebhook(
            @RequestBody(required = false) byte[] rawBody,
            @RequestHeader(value = STRIPE_SIGNATURE_HEADER, required = false) String signatureHeader) {
        signatureVerifier.verify(rawBody == null ? new byte[0] : rawBody, signatureHeader);
        throw new ApiException(
                HttpStatus.NOT_IMPLEMENTED,
                "WEBHOOK_PROCESSING_NOT_IMPLEMENTED",
                "Webhook processing is not implemented yet.");
    }
}
