package com.example.systemintegration.order.batch;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.nio.file.Path;

/**
 * Step 8: settings of the CSV order import. The defaults live here, in code; override them with environment
 * variables or {@code --order.import.inbox=...}.
 *
 * @param inbox      where the partner drops its files (SFTP, a shared folder...)
 * @param processed  where a file goes once it is fully imported
 * @param cron       when the nightly import runs (second minute hour day month weekday); "-" turns it off
 * @param chunkSize  lines per transaction: bigger = faster, but more to redo after a failure
 * @param skipLimit  bad lines tolerated per run; one more fails the run, which can then be restarted
 * @param retryLimit retries of a transient database error before giving up on a chunk
 */
@ConfigurationProperties("order.import")
public record OrderImportProperties(
        @DefaultValue("import/inbox") Path inbox,
        @DefaultValue("import/processed") Path processed,
        @DefaultValue("0 0 2 * * *") String cron,
        @DefaultValue("10") int chunkSize,
        @DefaultValue("5") int skipLimit,
        @DefaultValue("3") int retryLimit
) {
}
