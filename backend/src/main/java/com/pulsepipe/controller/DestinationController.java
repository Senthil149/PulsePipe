package com.pulsepipe.controller;

import com.pulsepipe.dto.DestinationDtos;
import com.pulsepipe.service.DestinationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/destinations")
@Tag(name = "Destinations")
public class DestinationController {
    private final DestinationService destinations;

    public DestinationController(DestinationService destinations) {
        this.destinations = destinations;
    }

    @GetMapping
    @Operation(summary = "List configured destinations without exposing encrypted or plaintext signing secrets")
    public List<DestinationDtos.DestinationDto> list() {
        return destinations.list();
    }

    @GetMapping("/{code}")
    @Operation(summary = "Get sanitized details for a single destination")
    public DestinationDtos.DestinationDto get(@PathVariable String code) {
        return destinations.get(code);
    }

    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Create a new destination; returns the generated signing secret once for WEBHOOK mode")
    public DestinationDtos.DestinationSecretResponse create(@Valid @RequestBody DestinationDtos.CreateDestinationRequest req) {
        return destinations.create(req);
    }

    @PutMapping("/{code}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Update destination configuration; generates and returns a secret once if entering WEBHOOK mode without one")
    public DestinationDtos.DestinationSecretResponse update(@PathVariable String code,
                                                            @Valid @RequestBody DestinationDtos.UpdateDestinationRequest req) {
        return destinations.update(code, req);
    }

    @PostMapping("/{code}/rotate-secret")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Rotate the signing secret for a WEBHOOK destination, retaining the previous secret during the grace window")
    public DestinationDtos.RotateSecretResponse rotateSecret(@PathVariable String code) {
        return destinations.rotateSecret(code);
    }

    @PostMapping("/{code}/test")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Send a signed PULSEPIPE_TEST ping through the hardened webhook path without touching events or circuit state")
    public DestinationDtos.WebhookTestResponse test(@PathVariable String code) {
        return destinations.testWebhook(code);
    }
}
