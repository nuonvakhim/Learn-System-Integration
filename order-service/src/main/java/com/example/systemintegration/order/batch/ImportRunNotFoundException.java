package com.example.systemintegration.order.batch;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

/** Step 8: no import run (job execution) with this id. */
@ResponseStatus(HttpStatus.NOT_FOUND)
public class ImportRunNotFoundException extends RuntimeException {

    public ImportRunNotFoundException(long jobExecutionId) {
        super("No order import run " + jobExecutionId);
    }
}
