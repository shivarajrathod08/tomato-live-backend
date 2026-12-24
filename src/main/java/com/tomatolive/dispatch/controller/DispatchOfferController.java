package com.tomatolive.dispatch.controller;

import com.tomatolive.auth.security.AuthenticatedPrincipal;
import com.tomatolive.dispatch.dto.AcceptOfferResponse;
import com.tomatolive.dispatch.dto.DispatchOffersResponse;
import com.tomatolive.dispatch.service.DispatchService;
import com.tomatolive.shared.config.OpenApiConfiguration;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/riders")
@SecurityRequirement(name = OpenApiConfiguration.BEARER_AUTH_SCHEME)
public class DispatchOfferController {

    private final DispatchService dispatchService;

    public DispatchOfferController(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    @GetMapping("/{id}/offers")
    @PreAuthorize("hasRole('RIDER')")
    public DispatchOffersResponse listOffers(
            @PathVariable("id") UUID riderId,
            Authentication authentication) {
        AuthenticatedPrincipal principal = (AuthenticatedPrincipal) authentication.getPrincipal();
        return dispatchService.listOffers(principal, riderId);
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @PreAuthorize("hasRole('RIDER')")
    public AcceptOfferResponse acceptOffer(
            @PathVariable("id") UUID riderId,
            @PathVariable("offerId") UUID offerId,
            Authentication authentication) {
        AuthenticatedPrincipal principal = (AuthenticatedPrincipal) authentication.getPrincipal();
        return dispatchService.acceptOffer(principal, riderId, offerId);
    }
}
