package com.example.systemintegration.inventory.api;

import com.example.systemintegration.inventory.messaging.DeadLetterReplayer;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operator endpoint: after fixing the cause of a failure, replay the dead-lettered messages.
 *
 * <pre>
 * curl -X POST "localhost:8081/api/admin/dlq/replay?max=10"
 * </pre>
 *
 * TODO (production): protect /api/admin/** with authentication + an admin role (e.g. Spring Security).
 */
@RestController
@RequestMapping("/api/admin/dlq")
@RequiredArgsConstructor
public class DeadLetterController {

    private static final int MAX_PER_CALL = 100;

    private final DeadLetterReplayer replayer;

    public record ReplayResponse(int replayed) {
    }

    @PostMapping("/replay")
    public ReplayResponse replay(@RequestParam(defaultValue = "10") int max) {
        return new ReplayResponse(replayer.replay(Math.clamp(max, 1, MAX_PER_CALL)));
    }
}
