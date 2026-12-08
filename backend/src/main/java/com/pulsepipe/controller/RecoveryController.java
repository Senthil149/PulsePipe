package com.pulsepipe.controller;

import com.pulsepipe.dto.PageResponse;
import com.pulsepipe.dto.RecoveryDtos;
import com.pulsepipe.service.PlaybookAdminService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/recovery")
@Tag(name = "Recovery", description = "Self-healing playbooks and the recovery action log")
public class RecoveryController {
    private final PlaybookAdminService playbooks;

    public RecoveryController(PlaybookAdminService playbooks) {
        this.playbooks = playbooks;
    }

    @GetMapping("/playbooks")
    public List<RecoveryDtos.PlaybookDto> playbooks() {
        return playbooks.list();
    }

    @PutMapping("/playbooks/{code}")
    @PreAuthorize("hasRole('OPERATOR')")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Request a playbook policy change (requires ADMIN approval before it applies)")
    public RecoveryDtos.OperationResult change(@PathVariable String code, @Valid @RequestBody RecoveryDtos.PlaybookChangeRequest req) {
        return playbooks.requestChange(code, req);
    }

    @GetMapping("/actions")
    @Operation(summary = "Recovery action log (automatic, manual and approved)")
    public PageResponse<RecoveryDtos.RecoveryActionDto> actions(@RequestParam(required = false) String playbook,
                                                                @RequestParam(defaultValue = "0") int page,
                                                                @RequestParam(defaultValue = "50") int size) {
        return playbooks.actions(playbook, page, size);
    }
}
