package com.example.systemintegration;

import org.springframework.boot.SpringApplication;

public class TestSystemIntegrationApplication {

    public static void main(String[] args) {
        SpringApplication.from(SystemIntegrationApplication::main).with(TestcontainersConfiguration.class).run(args);
    }

}
