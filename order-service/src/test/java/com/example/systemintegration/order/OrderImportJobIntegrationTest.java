package com.example.systemintegration.order;

import com.example.systemintegration.order.RabbitTestSupport.EventCapture;
import com.example.systemintegration.order.RabbitTestSupport.Received;
import com.example.systemintegration.order.batch.ImportRun;
import com.example.systemintegration.order.batch.ImportRun.ImportReject;
import com.example.systemintegration.order.batch.OrderImports;
import com.example.systemintegration.order.messaging.RabbitConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Step 8: the CSV order import (Spring Batch), against a real PostgreSQL (the BATCH_* tables, the unique
 * external_ref) and RabbitMQ (imported orders enter the saga through the outbox).
 * <p>
 * Defaults used here: chunks of 10 lines, at most 5 skipped lines per run. Every test uses its own external_ref
 * prefix and its own files (a {@link TempDir}), because the database is shared by all tests.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class OrderImportJobIntegrationTest {

    static final String HEADER = "external_ref,customer_name,product,quantity,unit_price";

    @Autowired
    OrderImports orderImports;

    @Autowired
    OrderRepository orderRepository;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockMvcTester mvc;

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    AmqpAdmin admin;

    @Autowired
    JsonMapper json;

    @TempDir
    Path dir;

    String prefix;

    @BeforeEach
    void setUp() {
        prefix = "T" + UUID.randomUUID().toString().substring(0, 8) + "-";
    }

    @Test
    void everyValidLineBecomesAnOrderThatEntersTheSaga_committedChunkByChunk() throws Exception {
        EventCapture orderEvents = new EventCapture(admin, rabbit, json, RabbitConfig.ORDERS_EXCHANGE, "order.created");
        List<String> lines = new ArrayList<>();
        lines.add(prefix + "1,\"Sok, Dara\",Keyboard,2,25.00"); // a quoted value may contain the delimiter
        for (int i = 2; i <= 12; i++) {
            lines.add(validLine(i));
        }

        ImportRun run = orderImports.importFile(csv("orders.csv", lines));

        assertThat(run.status()).isEqualTo("COMPLETED");
        assertThat(run.read()).isEqualTo(12);
        assertThat(run.written()).isEqualTo(12);
        assertThat(run.commits()).isEqualTo(2); // 12 lines, chunks of 10: two transactions, not twelve
        assertThat(run.rejects()).isEmpty();
        assertThat(countOrders()).isEqualTo(12);

        Order first = orderRepository.findByExternalRef(prefix + "1").orElseThrow();
        assertThat(first.getCustomerName()).isEqualTo("Sok, Dara");
        assertThat(first.getTotalPrice()).isEqualByComparingTo(new BigDecimal("50.00"));
        assertThat(first.getStatus()).isEqualTo(OrderStatus.CREATED);
        // The same OrderCreated as an API order, through the same outbox: inventory can't tell the difference.
        Received created = orderEvents.await("order.created", first.getId());
        assertThat(created.body().get("product")).isEqualTo("Keyboard");
    }

    @Test
    void badLinesAreSkippedAndRecorded_theRestOfTheFileIsImported() throws Exception {
        Path file = csv("orders.csv", List.of(
                validLine(1),                                     // line 2
                prefix + "2,Dara,Keyboard,1",                     // line 3: 4 columns       -> read skip
                prefix + "3,Dara,Keyboard,two,25.00",             // line 4: not a number    -> read skip
                prefix + "4,Dara,Keyboard,0,25.00",               // line 5: quantity 0      -> process skip
                prefix + "5,,Keyboard,1,25.00",                   // line 6: no customer     -> process skip
                validLine(6)));                                   // line 7

        ImportRun run = orderImports.importFile(file);

        assertThat(run.status()).isEqualTo("COMPLETED"); // 4 bad lines <= skip limit 5: the run still succeeds
        assertThat(run.written()).isEqualTo(2);
        assertThat(run.skipped()).isEqualTo(4);
        assertThat(countOrders()).isEqualTo(2);
        assertThat(run.rejects()).extracting(ImportReject::lineNumber).containsExactly(3, 4, 5, 6);
        assertThat(run.rejects()).extracting(ImportReject::externalRef)
                .containsExactly(prefix + "2", prefix + "3", prefix + "4", prefix + "5");
        assertThat(run.rejects().get(0).reason()).contains("IncorrectTokenCountException");
        assertThat(run.rejects().get(1).reason()).contains("NumberFormatException");
        assertThat(run.rejects().get(2).reason()).startsWith("quantity:");
        assertThat(run.rejects().get(3).reason()).startsWith("customer_name:");
        assertThat(run.rejects().get(3).rawLine()).isEqualTo(prefix + "5,,Keyboard,1,25.00"); // ready to fix and resend

        // The operations team sees the same through the admin endpoint.
        assertThat(mvc.get().uri("/admin/order-imports/{id}", run.jobExecutionId()))
                .hasStatusOk()
                .bodyJson().extractingPath("$.rejects").asArray().hasSize(4);
        assertThat(mvc.get().uri("/admin/order-imports/{id}", 999_999_999)).hasStatus(HttpStatus.NOT_FOUND);
    }

    @Test
    void aFileIsImportedOnce_andALineIsImportedOnce() throws Exception {
        Path file = csv("orders.csv", List.of(validLine(1), validLine(2), validLine(3)));
        assertThat(orderImports.importFile(file).written()).isEqualTo(3);

        // Same file = same job instance, already COMPLETED: Spring Batch refuses to run it again.
        assertThatThrownBy(() -> orderImports.importFile(file)).isInstanceOf(JobInstanceAlreadyCompleteException.class);

        // The partner re-sends the same lines under another name: a new job instance, but every line is filtered.
        ImportRun resent = orderImports.importFile(Files.copy(file, dir.resolve("orders-resent.csv")));
        assertThat(resent.status()).isEqualTo("COMPLETED");
        assertThat(resent.written()).isZero();
        assertThat(resent.filtered()).isEqualTo(3);
        assertThat(countOrders()).isEqualTo(3);
    }

    @Test
    void aDuplicateInsideOneChunkFailsTheWrite_theChunkIsScannedAndOnlyTheDuplicateIsDropped() throws Exception {
        // Both A lines pass the processor (neither is in the database yet), so the duplicate is only found when the
        // chunk is written: the UNIQUE constraint fails the flush, the chunk rolls back, and Spring Batch writes the
        // items again one transaction each. The second A then finds the first one and is filtered.
        Path file = csv("orders.csv", List.of(validLine(1), validLine(2), validLine(1), validLine(3)));

        ImportRun run = orderImports.importFile(file);

        assertThat(run.status()).isEqualTo("COMPLETED");
        assertThat(run.written()).isEqualTo(3);
        assertThat(run.filtered()).isEqualTo(1);
        assertThat(run.rollbacks()).isGreaterThanOrEqualTo(1); // the failed chunk write
        assertThat(countOrders()).isEqualTo(3);
    }

    @Test
    void tooManyBadLinesFailTheRun_afterFixingTheFileARestartContinuesFromTheLastCommit() throws Exception {
        List<String> lines = new ArrayList<>();
        for (int i = 1; i <= 25; i++) {
            lines.add(i >= 11 && i <= 16 ? badLine(i) : validLine(i)); // lines 12..17 of the file: 6 bad lines
        }
        Path file = csv("orders.csv", lines);

        ImportRun failed = orderImports.importFile(file);

        // Chunk 1 (lines 2..11) committed. Chunk 2 hit its 6th bad line: over the limit, rolled back, run FAILED.
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(countOrders()).isEqualTo(10);
        // The 5 skips before the limit were recorded in their own transactions, so the rollback did not erase them.
        assertThat(failed.rejects()).extracting(ImportReject::lineNumber).containsExactly(12, 13, 14, 15, 16);

        // Someone fixes the bad lines IN PLACE (same number of lines: the restart counts lines to find its place).
        for (int i = 11; i <= 16; i++) {
            lines.set(i - 1, validLine(i));
        }
        csv("orders.csv", lines);

        ImportRun restarted = orderImports.restart(failed.jobExecutionId());

        assertThat(restarted.status()).isEqualTo("COMPLETED");
        assertThat(restarted.jobExecutionId()).isNotEqualTo(failed.jobExecutionId()); // a new execution, same instance
        assertThat(restarted.read()).isEqualTo(15);   // lines 12..26 only: chunk 1 was not read again
        assertThat(restarted.written()).isEqualTo(15);
        assertThat(restarted.rejects()).isEmpty();
        assertThat(countOrders()).isEqualTo(25);      // nothing imported twice
    }

    @Test
    void theInboxRunImportsEachFile_movesFinishedOnes_andRestartsAFailedOneOnTheNextRun() throws Exception {
        Path inbox = Files.createDirectories(dir.resolve("inbox"));
        Path processed = dir.resolve("processed");
        csv(inbox.resolve("a-good.csv"), List.of(validLine(1), validLine(2)));
        List<String> bad = new ArrayList<>();
        for (int i = 3; i <= 9; i++) {
            bad.add(badLine(i)); // 7 bad lines: over the skip limit
        }
        csv(inbox.resolve("b-bad.csv"), bad);

        List<ImportRun> night1 = orderImports.importInbox(inbox, processed);

        assertThat(night1).extracting(ImportRun::status).containsExactly("COMPLETED", "FAILED");
        assertThat(processed.resolve("a-good.csv")).exists();
        assertThat(inbox.resolve("b-bad.csv")).exists(); // a failed file waits in the inbox to be fixed

        List<String> fixed = new ArrayList<>();
        for (int i = 3; i <= 9; i++) {
            fixed.add(validLine(i));
        }
        csv(inbox.resolve("b-bad.csv"), fixed);
        Files.copy(processed.resolve("a-good.csv"), inbox.resolve("a-good.csv")); // and the good file sent twice

        List<ImportRun> night2 = orderImports.importInbox(inbox, processed);

        assertThat(night2).singleElement().satisfies(run -> {   // a-good.csv: already COMPLETED, just moved away
            assertThat(run.file()).endsWith("b-bad.csv");
            assertThat(run.status()).isEqualTo("COMPLETED");  // same file path = same instance = a restart
            assertThat(run.written()).isEqualTo(7);
        });
        assertThat(inbox.resolve("a-good.csv")).doesNotExist();
        assertThat(processed.resolve("b-bad.csv")).exists();
        assertThat(countOrders()).isEqualTo(9);
    }

    private String validLine(int i) {
        return prefix + i + ",Dara,Keyboard,2,25.00";
    }

    private String badLine(int i) {
        return prefix + i + ",Dara,Keyboard,0,25.00"; // quantity 0
    }

    private Path csv(String name, List<String> lines) throws IOException {
        return csv(dir.resolve(name), lines);
    }

    private static Path csv(Path file, List<String> lines) throws IOException {
        List<String> content = new ArrayList<>();
        content.add(HEADER);
        content.addAll(lines);
        return Files.write(file, content);
    }

    private long countOrders() {
        Long count = jdbc.queryForObject("select count(*) from orders where external_ref like ?", Long.class, prefix + "%");
        return count == null ? 0 : count;
    }
}
