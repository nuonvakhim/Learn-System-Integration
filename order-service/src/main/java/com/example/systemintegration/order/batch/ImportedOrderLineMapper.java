package com.example.systemintegration.order.batch;

import org.springframework.batch.infrastructure.item.file.LineMapper;
import org.springframework.batch.infrastructure.item.file.transform.DelimitedLineTokenizer;
import org.springframework.batch.infrastructure.item.file.transform.FieldSet;

/**
 * Step 8: turns one CSV line into an {@link ImportedOrderLine}.
 * <p>
 * Anything that does not even parse (wrong number of columns, "two" as a quantity) throws here. The
 * {@code FlatFileItemReader} wraps it in a {@code FlatFileParseException} that carries the line number and the raw
 * line, and the step's skip policy decides whether to skip the line (a "read skip") or fail.
 * <p>
 * A lambda would do; a class keeps the column names in one place. The tokenizer handles quoted values
 * ({@code "Sok, Dara"}) and is strict: a line must have exactly {@link #COLUMNS} columns.
 */
class ImportedOrderLineMapper implements LineMapper<ImportedOrderLine> {

    static final String[] COLUMNS = {"external_ref", "customer_name", "product", "quantity", "unit_price"};

    private final DelimitedLineTokenizer tokenizer = new DelimitedLineTokenizer(",");

    ImportedOrderLineMapper() {
        tokenizer.setNames(COLUMNS);
    }

    @Override
    public ImportedOrderLine mapLine(String line, int lineNumber) {
        FieldSet fields = tokenizer.tokenize(line);
        return new ImportedOrderLine(
                lineNumber,
                fields.readString("external_ref"),
                fields.readString("customer_name"),
                fields.readString("product"),
                fields.readInt("quantity"),
                fields.readBigDecimal("unit_price"),
                line);
    }
}
