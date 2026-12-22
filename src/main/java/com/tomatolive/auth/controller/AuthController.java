package com.tomatolive.auth.controller;

import com.tomatolive.auth.dto.RegisterCustomerRequest;
import com.tomatolive.auth.dto.RegisterCustomerResponse;
import com.tomatolive.auth.service.CustomerRegistrationService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final CustomerRegistrationService customerRegistrationService;

    public AuthController(CustomerRegistrationService customerRegistrationService) {
        this.customerRegistrationService = customerRegistrationService;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public RegisterCustomerResponse register(@Valid @RequestBody RegisterCustomerRequest request) {
        return customerRegistrationService.register(request);
    }
}
