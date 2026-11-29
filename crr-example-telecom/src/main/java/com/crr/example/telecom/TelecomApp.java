package com.crr.example.telecom;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * The telecom self-care example: the engine (classify → route → resolve) plus this package's
 * domain — phone numbers as records, 14 read-only tools over a fixture snapshot, and the JSON
 * config under resources/crr/. Run it and open http://localhost:8080.
 */
@SpringBootApplication
public class TelecomApp {

    public static void main(String[] args) {
        SpringApplication.run(TelecomApp.class, args);
    }
}
