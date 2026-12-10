package com.pulsepipe.recovery;

import com.pulsepipe.analytics.PipelineSignal;
import com.pulsepipe.entity.AttemptType;
import com.pulsepipe.entity.Event;
import com.pulsepipe.entity.EventStatus;
import com.pulsepipe.entity.RecoveryAction;
import com.pulsepipe.repository.EventRepository;
import com.pulsepipe.repository.EventStateRepository;
import com.pulsepipe.security.CurrentActor;
import com.pulsepipe.worker.WorkSignal;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Requeues exactly the event set captured at request time; events that changed state since are skipped. */
@Component
public class BulkReplayExecutor implements ApprovedActionExecutor {
    private final EventRepository events;
    private final EventStateRepository state;
    private final WorkSignal workSignal;
    private final ApplicationEventPublisher publisher;

    public BulkReplayExecutor(EventRepository events, EventStateRepository state, WorkSignal workSignal,
                              ApplicationEventPublisher publisher) {
        this.events = events;
        this.state = state;
        this.workSignal = workSignal;
        this.publisher = publisher;
    }

    @Override
    public String actionType() {
        return "BULK_REPLAY";
    }

    @Override
    public Result execute(RecoveryAction action) {
        List<UUID> ids = new ArrayList<>();
        action.getParameters().path("eventIds").forEach(n -> ids.add(UUID.fromString(n.asText())));
        List<Event> found = events.findByEventIdIn(ids);
        String actor = CurrentActor.name();
        List<Long> requeued = state.requeue(found.stream().map(Event::getId).toList(), EventStatus.REPLAYABLE, AttemptType.BULK_REPLAY, actor);
        int skipped = ids.size() - requeued.size();
        found.stream().filter(e -> requeued.contains(e.getId())).limit(200).forEach(e ->
                publisher.publishEvent(PipelineSignal.event("REPLAY_QUEUED", e.getEventId(), e.getEventType(),
                        e.getDestination(), "PENDING", "Approved bulk replay #" + action.getId())));
        publisher.publishEvent(PipelineSignal.system("RECOVERY_ACTION", action.getDestination(),
                "Bulk replay #" + action.getId() + " requeued " + requeued.size() + " event(s)", Map.of("actionId", action.getId())));
        workSignal.notifyWork();
        return new Result("Requeued " + requeued.size() + " event(s) for BULK_REPLAY"
                + (skipped > 0 ? "; skipped " + skipped + " no longer eligible (already replayed or processed)" : ""), requeued.size());
    }
}
