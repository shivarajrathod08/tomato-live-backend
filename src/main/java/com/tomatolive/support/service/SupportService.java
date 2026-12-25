package com.tomatolive.support.service;

import com.tomatolive.auth.security.AuthenticatedPrincipal;
import com.tomatolive.support.dto.SupportAskRequest;
import com.tomatolive.support.dto.SupportAskResponse;
import com.tomatolive.shared.exception.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class SupportService {

    public SupportAskResponse ask(AuthenticatedPrincipal principal, SupportAskRequest request) {
        throw new ApiException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "SUPPORT_AI_UNAVAILABLE",
                "AI support service is currently unavailable.");
    }
}
