package com.example.systemintegration.order.batch;

import com.example.systemintegration.order.OrderRepository;
import com.example.systemintegration.order.api.CreateOrderRequest;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.batch.infrastructure.item.validator.ValidationException;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * Step 8, the "P" of read-process-write: decide what to do with one line.
 * <ul>
 *   <li><b>Invalid</b> (blank customer, quantity 0...): throw {@link ValidationException}. The step skips the line
 *       (a "process skip") and {@link ImportRejectRecorder} writes it to the rejects table.</li>
 *   <li><b>Already imported</b> (its external_ref exists): return {@code null}. Spring Batch calls that
 *       <b>filtering</b>: the item is dropped, counted in filterCount, and is not an error. This makes a re-sent
 *       file, or a line repeated in a later file, harmless: the import is idempotent.</li>
 *   <li>Otherwise: hand it to the writer.</li>
 * </ul>
 * The rules are the REST API's own ({@link CreateOrderRequest}'s annotations), checked with the same Validator.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class ImportedOrderProcessor implements ItemProcessor<ImportedOrderLine, ImportedOrder> {

    static final int MAX_EXTERNAL_REF_LENGTH = 64; // the column's size (V6 migration)

    private final Validator validator;
    private final OrderRepository orderRepository;

    @Override
    public @Nullable ImportedOrder process(ImportedOrderLine line) {
        CreateOrderRequest request = line.toRequest();

        List<String> problems = new ArrayList<>();
        if (!StringUtils.hasText(line.externalRef())) {
            problems.add("external_ref: must not be blank");
        } else if (line.externalRef().length() > MAX_EXTERNAL_REF_LENGTH) {
            problems.add("external_ref: longer than " + MAX_EXTERNAL_REF_LENGTH + " characters");
        }
        validator.validate(request).forEach(violation ->
                problems.add(csvColumn(violation.getPropertyPath().toString()) + ": " + violation.getMessage()));
        if (!problems.isEmpty()) {
            problems.sort(null); // a stable message, whatever order the Validator reports in
            throw new ValidationException(String.join("; ", problems));
        }

        if (orderRepository.existsByExternalRef(line.externalRef())) {
            log.info("Line {}: partner order {} was imported before, skipping it", line.lineNumber(), line.externalRef());
            return null; // filtered, not an error
        }
        return new ImportedOrder(line, request);
    }

    /** customerName -> customer_name: report the column the partner knows, not our Java field. */
    private static String csvColumn(String property) {
        return property.replaceAll("([A-Z])", "_$1").toLowerCase();
    }
}
