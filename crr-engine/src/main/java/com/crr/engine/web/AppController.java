package com.crr.engine.web;

import com.crr.engine.spi.RecordDirectory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * GET /v1/app — what the bundled UI needs to dress itself for the domain, before sign-in: the app's
 * name and tagline, the sign-in hint, and what a record is called. No token needed (WebConfig).
 */
@RestController
public class AppController {

    private final RecordDirectory records;
    private final String title;
    private final String tagline;
    private final String loginHint;

    public AppController(RecordDirectory records,
                         @Value("${crr.app.title:Assistant}") String title,
                         @Value("${crr.app.tagline:Answers come from your account; actions stay with you.}") String tagline,
                         @Value("${crr.app.login-hint:}") String loginHint) {
        this.records = records;
        this.title = title;
        this.tagline = tagline;
        this.loginHint = loginHint;
    }

    @GetMapping("/v1/app")
    public Map<String, Object> app() {
        Map<String, Object> app = new LinkedHashMap<>();
        app.put("title", title);
        app.put("tagline", tagline);
        app.put("loginHint", loginHint);
        app.put("recordNoun", records.noun());
        app.put("recordNounPlural", records.nounPlural());
        app.put("recordKinds", records.kinds());
        return app;
    }
}
