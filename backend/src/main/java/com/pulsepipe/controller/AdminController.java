package com.pulsepipe.controller;

import com.pulsepipe.dto.EventDtos;
import com.pulsepipe.dto.OpsDtos;
import com.pulsepipe.integration.simulator.SimulatorService;
import com.pulsepipe.service.ApiKeyService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class AdminController {
    private final ApiKeyService apiKeys;
    private final SimulatorService simulator;

    public AdminController(ApiKeyService apiKeys, SimulatorService simulator) {
        this.apiKeys = apiKeys;
        this.simulator = simulator;
    }

    @Tag(name = "API keys")
    @GetMapping("/api-keys")
    @PreAuthorize("hasRole('ADMIN')")
    public List<OpsDtos.ApiKeyDto> listKeys() {
        return apiKeys.list();
    }

    @Tag(name = "API keys")
    @PostMapping("/api-keys")
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Create an API key for an external producer. The plaintext key is returned once.")
    public OpsDtos.CreatedApiKey createKey(@Valid @RequestBody OpsDtos.CreateApiKeyRequest req) {
        return apiKeys.create(req.name(), req.tenantId());
    }

    @Tag(name = "API keys")
    @DeleteMapping("/api-keys/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeKey(@PathVariable Long id) {
        apiKeys.revoke(id);
    }

    @Tag(name = "Simulator (demo)")
    @GetMapping("/simulator")
    public OpsDtos.SimulatorStatus simulatorStatus() {
        return simulator.status();
    }

    @Tag(name = "Simulator (demo)")
    @PostMapping("/simulator/generate")
    @PreAuthorize("hasRole('OPERATOR')")
    @Operation(summary = "Generate synthetic demo events through the real ingestion path")
    public EventDtos.BatchResponse generate(@Valid @RequestBody OpsDtos.GenerateRequest req) {
        return simulator.generate(req.count(), req.eventTypes(), req.invalidPercent() == null ? 0 : req.invalidPercent());
    }

    @Tag(name = "Simulator (demo)")
    @PostMapping("/simulator/traffic")
    @PreAuthorize("hasRole('OPERATOR')")
    public OpsDtos.SimulatorStatus traffic(@Valid @RequestBody OpsDtos.TrafficRequest req) {
        return simulator.setTraffic(req.enabled(), req.eventsPerSecond());
    }

    @Tag(name = "Simulator (demo)")
    @PutMapping("/simulator/injections/{destination}")
    @PreAuthorize("hasRole('OPERATOR')")
    @Operation(summary = "Inject failures into a simulated destination (NETWORK_ERROR, TIMEOUT, SERVER_ERROR, OUTAGE, PERMANENT_REJECTION, UNKNOWN_ERROR)")
    public OpsDtos.FailureInjectionDto inject(@PathVariable String destination, @Valid @RequestBody OpsDtos.FailureInjectionRequest req) {
        return simulator.inject(destination, req);
    }

    @Tag(name = "Simulator (demo)")
    @DeleteMapping("/simulator/injections/{destination}")
    @PreAuthorize("hasRole('OPERATOR')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void clearInjection(@PathVariable String destination) {
        simulator.clearInjection(destination);
    }
}
