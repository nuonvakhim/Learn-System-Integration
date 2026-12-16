package com.example.systemintegration.order.batch;

import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.step.StepExecution;

import java.util.List;

/**
 * Step 8: what one run of the import did, for logs, the admin endpoint and tests.
 *
 * @param read     lines read and parsed in this run (not those that failed to parse: they count as skipped).
 *                 After a restart: only the lines after the last commit
 * @param written  orders created
 * @param filtered lines dropped because their order was imported before
 * @param skipped  bad lines, recorded in order_import_reject
 */
public record ImportRun(
        long jobExecutionId,
        String file,
        String status,
        String exitDescription,
        long read,
        long written,
        long filtered,
        long skipped,
        long commits,
        long rollbacks,
        List<ImportReject> rejects
) {
    static ImportRun of(JobExecution execution, List<ImportReject> rejects) {
        long read = 0, written = 0, filtered = 0, skipped = 0, commits = 0, rollbacks = 0;
        for (StepExecution step : execution.getStepExecutions()) {
            read += step.getReadCount();
            written += step.getWriteCount();
            filtered += step.getFilterCount();
            skipped += step.getSkipCount();
            commits += step.getCommitCount();
            rollbacks += step.getRollbackCount();
        }
        return new ImportRun(
                execution.getId(),
                execution.getJobParameters().getString(OrderImportJobConfiguration.FILE),
                execution.getStatus().name(),
                execution.getExitStatus().getExitDescription(),
                read, written, filtered, skipped, commits, rollbacks,
                rejects);
    }

    /** A line the import skipped, and why. */
    public record ImportReject(int lineNumber, String externalRef, String reason, String rawLine) {
    }
}
