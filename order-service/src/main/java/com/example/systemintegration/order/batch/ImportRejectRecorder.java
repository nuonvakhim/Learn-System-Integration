package com.example.systemintegration.order.batch;

import lombok.extern.slf4j.Slf4j;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.listener.SkipListener;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.file.FlatFileParseException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;

/**
 * Step 8: writes every skipped line to {@code order_import_reject}, so that someone can fix it and send it again.
 * A skip that only shows up as "skipCount=3" in the job's statistics is data silently lost.
 * <p>
 * <b>Why REQUIRES_NEW?</b> Spring Batch calls skip listeners inside the chunk transaction, and that transaction can
 * still roll back after the skip: a later write failure in the same chunk rolls it back to scan it (and does not
 * read the lines again), and a skipped write is rolled back on purpose. An insert in the chunk transaction would
 * vanish with it. So each reject commits in its own short transaction: the rejects table is a log of what each
 * execution skipped, whatever happened to the chunk afterwards.
 * <p>
 * {@code @StepScope}: one instance per step execution, created when the step starts, so it can know which
 * execution and file it is recording for.
 */
@Slf4j
@Component
@StepScope
class ImportRejectRecorder implements SkipListener<ImportedOrderLine, ImportedOrder> {

    static final int MAX_REASON = 1000;
    static final int MAX_RAW_LINE = 2000;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate newTransaction;
    private final StepExecution stepExecution;

    ImportRejectRecorder(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                         @Value("#{stepExecution}") StepExecution stepExecution) {
        this.jdbc = jdbc;
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.stepExecution = stepExecution;
    }

    /** The line could not be parsed: wrong number of columns, "two" as a quantity... */
    @Override
    public void onSkipInRead(Throwable t) {
        if (t instanceof FlatFileParseException parse) {
            String raw = parse.getInput();
            record(parse.getLineNumber(), firstColumn(raw), describe(parse.getCause() != null ? parse.getCause() : parse), raw);
        } else {
            log.warn("Skipped an unreadable item that is not a parse error: {}", t.toString());
        }
    }

    /** The line parsed but broke a rule (the processor's ValidationException). */
    @Override
    public void onSkipInProcess(ImportedOrderLine line, Throwable t) {
        record(line.lineNumber(), line.externalRef(), t.getMessage(), line.rawLine());
    }

    /** The database refused the order (found while scanning a chunk whose write failed). */
    @Override
    public void onSkipInWrite(ImportedOrder order, Throwable t) {
        ImportedOrderLine line = order.line();
        record(line.lineNumber(), line.externalRef(), describe(NestedExceptionUtils.getMostSpecificCause(t)), line.rawLine());
    }

    private void record(int lineNumber, String externalRef, String reason, String rawLine) {
        String file = stepExecution.getJobExecution().getJobParameters().getString(OrderImportJobConfiguration.FILE);
        log.warn("Rejected line {} of {}: {}", lineNumber, file, reason);
        newTransaction.executeWithoutResult(status -> jdbc.update("""
                        insert into order_import_reject
                            (job_instance_id, job_execution_id, file_name, line_number, external_ref, reason, raw_line, rejected_at)
                        values (?, ?, ?, ?, ?, ?, ?, ?)
                        on conflict (job_execution_id, line_number) do nothing
                        """,
                stepExecution.getJobExecution().getJobInstance().getId(),
                stepExecution.getJobExecution().getId(),
                file,
                lineNumber,
                truncate(externalRef, ImportedOrderProcessor.MAX_EXTERNAL_REF_LENGTH),
                truncate(reason == null ? "unknown" : reason, MAX_REASON),
                truncate(rawLine, MAX_RAW_LINE),
                Timestamp.from(Instant.now())));
    }

    private static String describe(Throwable t) {
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }

    /** Best effort: for a line that did not parse, the external_ref is probably still its first value. */
    private static String firstColumn(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String first = raw.split(",", 2)[0].strip();
        return first.isEmpty() ? null : first;
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
