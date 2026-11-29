package com.crr.example.commerce;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * The e-commerce support example: the same engine as the telecom example, with orders as records,
 * nine read-only tools over a fixture snapshot, and its own JSON config under resources/crr/.
 * Nothing in the engine changed to support it. Run it and open http://localhost:8081.
 */
@SpringBootApplication
public class CommerceApp {

    public static void main(String[] args) {
        SpringApplication.run(CommerceApp.class, args);
    }
}
