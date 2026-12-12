package com.pulsepipe.recovery;

import com.pulsepipe.entity.RecoveryPlaybook;
import com.pulsepipe.repository.RecoveryPlaybookRepository;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * In-memory snapshot of playbook configuration, refreshed periodically and after approved changes.
 *
 * <p><b>Multi-instance limitation:</b> Cache refresh runs immediately on the mutating JVM and within
 * the 15s scheduled refresh interval on peer instances.
 */
@Component
public class PlaybookRegistry {
    public static final String NETWORK_TIMEOUT = "NETWORK_TIMEOUT";
    public static final String DESTINATION_UNAVAILABLE = "DESTINATION_UNAVAILABLE";
    public static final String INVALID_PAYLOAD = "INVALID_PAYLOAD";
    public static final String REPEATED_FAILURE = "REPEATED_FAILURE";
    public static final String UNKNOWN_FAILURE = "UNKNOWN_FAILURE";
    public static final String DESTINATION_RECOVERED = "DESTINATION_RECOVERED";
    public static final String DLQ_BULK_REPLAY = "DLQ_BULK_REPLAY";
    public static final String POLICY_CHANGE = "POLICY_CHANGE";

    private final RecoveryPlaybookRepository repository;
    private volatile Map<String, RecoveryPlaybook> playbooks = Map.of();

    public PlaybookRegistry(RecoveryPlaybookRepository repository) {
        this.repository = repository;
    }

    @Scheduled(fixedDelay = 15_000, initialDelay = 0)
    @Transactional(readOnly = true)
    public void refresh() {
        playbooks = repository.findAll().stream().collect(Collectors.toUnmodifiableMap(RecoveryPlaybook::getCode, Function.identity()));
    }

    public Optional<RecoveryPlaybook> get(String code) {
        if (playbooks.isEmpty()) {
            refresh();
        }
        return Optional.ofNullable(playbooks.get(code));
    }

    public boolean isEnabled(String code) {
        return get(code).map(RecoveryPlaybook::isEnabled).orElse(false);
    }

    public List<RecoveryPlaybook> all() {
        if (playbooks.isEmpty()) {
            refresh();
        }
        return playbooks.values().stream().sorted(Comparator.comparing(RecoveryPlaybook::getCode)).toList();
    }
}
