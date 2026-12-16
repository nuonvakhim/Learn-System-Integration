package com.example.systemintegration.order.batch;

import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.DefaultJobParametersValidator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.file.FlatFileItemReader;
import org.springframework.batch.infrastructure.item.file.FlatFileParseException;
import org.springframework.batch.infrastructure.item.file.builder.FlatFileItemReaderBuilder;
import org.springframework.batch.infrastructure.item.validator.ValidationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.FileSystemResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Step 8: the import job. One job, one chunk-oriented step:
 * <pre>
 *   read 10 lines -> process each -> write the 10 -> COMMIT (orders + outbox rows + progress) -> next 10 ...
 * </pre>
 * The job's state (which file, how far, what was skipped) lives in the BATCH_* tables (V5 migration), which is
 * what makes it <b>restartable</b>: a failed run continues from its last commit instead of starting over.
 */
@Configuration
@EnableConfigurationProperties(OrderImportProperties.class)
public class OrderImportJobConfiguration {

    public static final String JOB_NAME = "importOrdersJob";
    public static final String STEP_NAME = "importOrdersStep";
    /** The one job parameter: the file to import. It is "identifying": one file = one job instance. */
    public static final String FILE = "file";

    /**
     * {@code @StepScope}: the reader is created when the step starts, not at startup, because only then is the
     * file known ({@code #{jobParameters['file']}}, late binding). One reader per run, so two files can be
     * imported at the same time.
     * <p>
     * Its return type is the class, not {@code ItemReader}: the step must see that it is an {@code ItemStream}
     * to save its position ("read.count") at each commit and skip back to it on a restart.
     */
    @Bean
    @StepScope
    FlatFileItemReader<ImportedOrderLine> importedOrderReader(@Value("#{jobParameters['file']}") String file) {
        return new FlatFileItemReaderBuilder<ImportedOrderLine>()
                .name("importedOrderReader")   // prefix of its keys in the step's execution context
                .resource(new FileSystemResource(file))
                .encoding("UTF-8")
                .linesToSkip(1)                // the header line
                .lineMapper(new ImportedOrderLineMapper())
                .strict(true)                  // a missing file fails the run instead of importing nothing
                .build();
    }

    @Bean
    Step importOrdersStep(JobRepository jobRepository,
                          PlatformTransactionManager transactionManager,
                          FlatFileItemReader<ImportedOrderLine> importedOrderReader,
                          ImportedOrderProcessor processor,
                          ImportedOrderWriter writer,
                          ImportRejectRecorder rejectRecorder,
                          OrderImportProperties properties) {
        return new StepBuilder(STEP_NAME, jobRepository)
                .<ImportedOrderLine, ImportedOrder>chunk(properties.chunkSize())
                // The JPA transaction manager. Without this line the step uses a ResourcelessTransactionManager:
                // a "transaction" that does nothing, so the chunk would NOT be atomic.
                .transactionManager(transactionManager)
                .reader(importedOrderReader)
                .processor(processor)
                .writer(writer)
                .faultTolerant()
                // Skip: a problem with ONE line. Skip it, record it, carry on with the rest of the file.
                .skip(FlatFileParseException.class,         // read: the line does not parse
                        ValidationException.class,          // process: the line breaks a rule
                        DataIntegrityViolationException.class) // write: the database refuses it (duplicate)
                .skipLimit(properties.skipLimit())          // ...but a file full of errors is a bad file: stop
                // Retry: a problem with the MOMENT (a lock timeout, a dropped connection). Try the same again.
                .retry(TransientDataAccessException.class)
                .retryLimit(properties.retryLimit())        // never retry forever (CODE-002)
                .skipListener(rejectRecorder)
                .build();
    }

    @Bean
    Job importOrdersJob(JobRepository jobRepository, Step importOrdersStep) {
        return new JobBuilder(JOB_NAME, jobRepository)
                // Refuse to start without a file, instead of failing later inside the reader.
                .validator(new DefaultJobParametersValidator(new String[]{FILE}, new String[0]))
                .start(importOrdersStep)
                .build();
    }
}
