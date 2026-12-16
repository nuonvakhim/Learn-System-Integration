package com.example.systemintegration.order;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface OrderRepository extends JpaRepository<Order, Long> {

    boolean existsByExternalRef(String externalRef); // Step 8: was this CSV line imported already?

    Optional<Order> findByExternalRef(String externalRef);
}
