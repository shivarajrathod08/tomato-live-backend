package com.tomatolive.rider.controller;

import com.tomatolive.auth.security.AuthenticatedPrincipal;
import com.tomatolive.rider.dto.RiderStatusResponse;
import com.tomatolive.rider.dto.UpdateRiderAvailabilityRequest;
import com.tomatolive.rider.dto.UpdateRiderLocationRequest;
import com.tomatolive.rider.service.RiderStateService;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/riders/me")
public class RiderController {

    private final RiderStateService riderStateService;

    public RiderController(RiderStateService riderStateService) {
        this.riderStateService = riderStateService;
    }

    @PutMapping("/availability")
    @PreAuthorize("hasRole('RIDER')")
    public RiderStatusResponse updateAvailability(
            @Valid @RequestBody UpdateRiderAvailabilityRequest request,
            Authentication authentication) {
        AuthenticatedPrincipal principal = (AuthenticatedPrincipal) authentication.getPrincipal();
        return riderStateService.updateAvailability(principal, request);
    }

    @PutMapping("/location")
    @PreAuthorize("hasRole('RIDER')")
    public RiderStatusResponse updateLocation(
            @Valid @RequestBody UpdateRiderLocationRequest request,
            Authentication authentication) {
        AuthenticatedPrincipal principal = (AuthenticatedPrincipal) authentication.getPrincipal();
        return riderStateService.updateLocation(principal, request);
    }
}
