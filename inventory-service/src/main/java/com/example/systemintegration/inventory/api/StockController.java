package com.example.systemintegration.inventory.api;

import com.example.systemintegration.inventory.InventoryService;
import com.example.systemintegration.inventory.ProductStock;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Read-only view of stock, so you can watch the saga change it: {@code curl localhost:8081/api/stock}. */
@Tag(name = "Stock", description = "How many of each product can still be ordered")
@RestController
@RequestMapping(path = "/api/stock", produces = MediaType.APPLICATION_JSON_VALUE)
@RequiredArgsConstructor
public class StockController {

    private final InventoryService inventoryService;

    public record StockResponse(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) String product,
                                @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int available) {
        static StockResponse from(ProductStock stock) {
            return new StockResponse(stock.getProduct(), stock.getAvailable());
        }
    }

    @Operation(operationId = "listStock", summary = "List the stock of every product")
    @GetMapping
    public List<StockResponse> list() {
        return inventoryService.listStock().stream().map(StockResponse::from).toList();
    }

    @Operation(operationId = "getStock", summary = "Read the stock of one product")
    @ApiResponse(responseCode = "200", description = "The stock", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "Unknown product", content = @Content)
    @GetMapping("/{product}")
    public ResponseEntity<StockResponse> get(@PathVariable String product) {
        return ResponseEntity.of(inventoryService.findStock(product).map(StockResponse::from));
    }
}
