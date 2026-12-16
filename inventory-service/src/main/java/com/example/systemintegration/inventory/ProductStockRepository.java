package com.example.systemintegration.inventory;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ProductStockRepository extends JpaRepository<ProductStock, String> {

    /**
     * Check-and-decrement in ONE statement, so two concurrent orders can't both take the last item.
     * (Read stock, check in Java, then write would be a race: both read 1, both write 0, two items sold.)
     *
     * @return 1 if reserved, 0 if not enough stock or the product doesn't exist
     */
    @Modifying
    @Query("""
            update ProductStock s set s.available = s.available - :quantity
            where s.product = :product and s.available >= :quantity
            """)
    int reserve(@Param("product") String product, @Param("quantity") int quantity);

    @Modifying
    @Query("update ProductStock s set s.available = s.available + :quantity where s.product = :product")
    int release(@Param("product") String product, @Param("quantity") int quantity);
}
