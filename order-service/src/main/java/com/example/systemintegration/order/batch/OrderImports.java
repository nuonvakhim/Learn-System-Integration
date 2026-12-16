package com.example.systemintegration.order.batch;

import com.example.systemintegration.order.batch.ImportRun.ImportReject;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.InvalidJobParametersException;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobExecutionAlreadyRunningException;
import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.launch.JobRestartException;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Step 8: runs the import job for files in the inbox folder. Used by the nightly schedule
 * ({@link NightlyOrderImport}) and the admin endpoint ({@code api.OrderImportController}).
 * <p>
 * The file's path is the job's identifying parameter, so Spring Batch itself enforces the file rules:
 * <ul>
 *   <li>COMPLETED file started again: refused ({@link JobInstanceAlreadyCompleteException}). It is moved away.</li>
 *   <li>FAILED file started again: that is a <b>restart</b>. It continues after the last committed chunk.
 *       So a failed file stays in the inbox; fix its bad lines in place and the next run finishes it.</li>
 *   <li>Same file already running (nightly + manual at once): refused ({@link JobExecutionAlreadyRunningException}).</li>
 * </ul>
 * The job runs in the calling thread: Boot's JobOperator has no task executor unless you add one.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderImports {

    private final JobOperator jobOperator;
    private final Job importOrdersJob;
    private final JobRepository jobRepository;
    private final JdbcTemplate jdbc;
    private final OrderImportProperties properties;

    /** Imports every {@code *.csv} in the configured inbox, oldest name first. */
    public List<ImportRun> importInbox() {
        return importInbox(properties.inbox(), properties.processed());
    }

    public List<ImportRun> importInbox(Path inbox, Path processed) {
        List<Path> files;
        try {
            Files.createDirectories(inbox);
            try (Stream<Path> listing = Files.list(inbox)) {
                files = listing.filter(f -> f.getFileName().toString().endsWith(".csv")).sorted().toList();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the import inbox " + inbox, e);
        }
        log.info("Order import: {} file(s) in {}", files.size(), inbox.toAbsolutePath());

        List<ImportRun> runs = new ArrayList<>();
        for (Path file : files) {
            try {
                ImportRun run = importFile(file);
                runs.add(run);
                if (BatchStatus.COMPLETED.name().equals(run.status())) {
                    moveTo(processed, file);
                } else {
                    log.warn("Import of {} ended {}: it stays in the inbox. Fix the rejected lines in place "
                            + "(do not add or remove lines) and it restarts from its last commit.", file, run.status());
                }
            } catch (JobInstanceAlreadyCompleteException e) {
                log.info("{} was already imported completely, moving it to {}", file, processed);
                moveTo(processed, file);
            } catch (JobExecutionAlreadyRunningException e) {
                log.info("{} is being imported right now, leaving it alone", file);
            }
        }
        return runs;
    }

    /** Runs the job for one file: a new run, or the restart of a failed one. Returns when the job ends. */
    public ImportRun importFile(Path file) throws JobInstanceAlreadyCompleteException, JobExecutionAlreadyRunningException {
        JobParameters parameters = new JobParametersBuilder()
                .addString(OrderImportJobConfiguration.FILE, file.toAbsolutePath().normalize().toString())
                .toJobParameters();
        try {
            return summary(jobOperator.start(importOrdersJob, parameters));
        } catch (JobRestartException | InvalidJobParametersException e) {
            throw new IllegalStateException("Cannot run the import of " + file, e);
        }
    }

    /** Restarts a failed (or stopped) run by its execution id, e.g. after the file was fixed. */
    public ImportRun restart(long jobExecutionId) throws JobRestartException {
        JobExecution failed = jobRepository.getJobExecution(jobExecutionId);
        if (failed == null) {
            throw new ImportRunNotFoundException(jobExecutionId);
        }
        return summary(jobOperator.restart(failed));
    }

    public ImportRun find(long jobExecutionId) {
        JobExecution execution = jobRepository.getJobExecution(jobExecutionId);
        if (execution == null) {
            throw new ImportRunNotFoundException(jobExecutionId);
        }
        return summary(execution);
    }

    private ImportRun summary(JobExecution execution) {
        List<ImportReject> rejects = jdbc.query("""
                        select line_number, external_ref, reason, raw_line from order_import_reject
                        where job_execution_id = ? order by line_number
                        """,
                (rs, i) -> new ImportReject(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                execution.getId());
        ImportRun run = ImportRun.of(execution, rejects);
        log.info("Order import run {} of {}: {} (read={}, written={}, filtered={}, skipped={})", run.jobExecutionId(),
                run.file(), run.status(), run.read(), run.written(), run.filtered(), run.skipped());
        return run;
    }

    private static void moveTo(Path folder, Path file) {
        try {
            Files.createDirectories(folder);
            Files.move(file, folder.resolve(file.getFileName()), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot move " + file + " to " + folder, e);
        }
    }
}
