package com.tomatolive.support;

import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.support.SupportDtos.SupportAskRequest;
import com.tomatolive.support.SupportDtos.SupportAskResponse;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/support")
public class SupportController {

    private final AiSupportService aiSupportService;

    public SupportController(AiSupportService aiSupportService) {
        this.aiSupportService = aiSupportService;
    }

    @PostMapping("/ask")
    public SupportAskResponse askSupport(
        @Valid @RequestBody SupportAskRequest request,
        @AuthenticationPrincipal AuthPrincipal principal
    ) {
        return aiSupportService.ask(request, principal);
    }
}
