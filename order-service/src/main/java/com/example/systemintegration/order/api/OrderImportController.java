package com.example.systemintegration.order.api;

import com.example.systemintegration.order.batch.ImportRun;
import com.example.systemintegration.order.batch.OrderImports;
import lombok.RequiredArgsConstructor;
import org.springframework.batch.core.launch.JobRestartException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * Step 8: operate the CSV import by hand, for the operations team (in a real system: behind authentication).
 * <ul>
 *   <li>{@code POST /admin/order-imports/run}: import the inbox now, instead of waiting for the night.</li>
 *   <li>{@code GET /admin/order-imports/{executionId}}: what a run did, with its rejected lines.</li>
 *   <li>{@code POST /admin/order-imports/{executionId}/restart}: continue a failed run after fixing the file.</li>
 * </ul>
 * An unknown execution id is a 404 ({@code ImportRunNotFoundException}). It never takes a file path from the
 * request: only files already in the inbox are imported. The job runs inside the request (synchronous); a big
 * file would need an async JobOperator and polling.
 */
@RestController
@RequestMapping("/admin/order-imports")
@RequiredArgsConstructor
public class OrderImportController {

    private final OrderImports orderImports;

    @PostMapping("/run")
    public List<ImportRun> runNow() {
        return orderImports.importInbox();
    }

    @GetMapping("/{executionId}")
    public ImportRun find(@PathVariable long executionId) {
        return orderImports.find(executionId);
    }

    @PostMapping("/{executionId}/restart")
    public ImportRun restart(@PathVariable long executionId) {
        try {
            return orderImports.restart(executionId);
        } catch (JobRestartException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage()); // e.g. it already COMPLETED
        }
    }
}
