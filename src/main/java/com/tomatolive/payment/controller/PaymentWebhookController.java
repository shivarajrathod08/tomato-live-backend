package com.tomatolive.payment.controller;

import com.tomatolive.payment.dto.VerifiedPaymentEvent;
import com.tomatolive.payment.service.PaymentWebhookEventParser;
import com.tomatolive.payment.service.PaymentWebhookProcessingService;
import com.tomatolive.payment.service.PaymentWebhookSignatureVerifier;
import com.tomatolive.shared.exception.ApiError;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.List;
import org.springframework.http.MediaType;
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
    @Operation(
            summary = "Process signed payment webhook event",
            description = "Accepts X-Signature (or Stripe-Signature) formatted as t=<unix>,v1=<hex> computed with HMAC-SHA256 over <t>.<raw body>. Supports nested evaluator payload {\"id\",\"type\",\"data\":{\"order_id\",\"amount\"}} and legacy flat format.",
            parameters = {
                    @Parameter(
                            name = EVALUATOR_SIGNATURE_HEADER,
                            in = ParameterIn.HEADER,
                            description = "HMAC-SHA256 signature header formatted as t=<unix>,v1=<hex>"),
                    @Parameter(
                            name = STRIPE_SIGNATURE_HEADER,
                            in = ParameterIn.HEADER,
                            description = "Legacy HMAC-SHA256 signature header formatted as t=<unix>,v1=<hex>")
            },
            responses = {
                    @ApiResponse(responseCode = "200", description = "Webhook processed or idempotently ignored"),
                    @ApiResponse(
                            responseCode = "400",
                            description = "Invalid webhook event payload",
                            content = @Content(
                                    mediaType = MediaType.APPLICATION_JSON_VALUE,
                                    schema = @Schema(implementation = ApiError.class))),
                    @ApiResponse(
                            responseCode = "401",
                            description = "Invalid webhook signature",
                            content = @Content(
                                    mediaType = MediaType.APPLICATION_JSON_VALUE,
                                    schema = @Schema(implementation = ApiError.class))),
                    @ApiResponse(
                            responseCode = "409",
                            description = "Payment conflict or amount mismatch",
                            content = @Content(
                                    mediaType = MediaType.APPLICATION_JSON_VALUE,
                                    schema = @Schema(implementation = ApiError.class)))
            })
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
