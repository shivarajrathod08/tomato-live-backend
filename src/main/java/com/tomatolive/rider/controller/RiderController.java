package com.tomatolive.rider.controller;

import com.tomatolive.auth.security.AuthenticatedPrincipal;
import com.tomatolive.rider.dto.RiderLocationRequest;
import com.tomatolive.rider.dto.RiderStatusResponse;
import com.tomatolive.rider.dto.UpdateRiderAvailabilityRequest;
import com.tomatolive.rider.dto.UpdateRiderLocationRequest;
import com.tomatolive.rider.service.RiderStateService;
import com.tomatolive.shared.config.OpenApiConfiguration;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/riders")
@SecurityRequirement(name = OpenApiConfiguration.BEARER_AUTH_SCHEME)
public class RiderController {

    private final RiderStateService riderStateService;

    public RiderController(RiderStateService riderStateService) {
        this.riderStateService = riderStateService;
    }

    @PutMapping("/me/availability")
    @PreAuthorize("hasRole('RIDER')")
    public RiderStatusResponse updateAvailability(
            @Valid @RequestBody UpdateRiderAvailabilityRequest request,
            Authentication authentication) {
        AuthenticatedPrincipal principal = (AuthenticatedPrincipal) authentication.getPrincipal();
        return riderStateService.updateAvailability(principal, request);
    }

    @PutMapping("/me/location")
    @PreAuthorize("hasRole('RIDER')")
    public RiderStatusResponse updateLocation(
            @Valid @RequestBody UpdateRiderLocationRequest request,
            Authentication authentication) {
        AuthenticatedPrincipal principal = (AuthenticatedPrincipal) authentication.getPrincipal();
        return riderStateService.updateLocation(principal, request);
    }

    @PostMapping("/{id}/location")
    @PreAuthorize("hasRole('RIDER')")
    public RiderStatusResponse updateLocationById(
            @PathVariable("id") UUID riderId,
            @Valid @RequestBody RiderLocationRequest request,
            Authentication authentication) {
        AuthenticatedPrincipal principal = (AuthenticatedPrincipal) authentication.getPrincipal();
        return riderStateService.updateLocationById(principal, riderId, request);
    }
}
