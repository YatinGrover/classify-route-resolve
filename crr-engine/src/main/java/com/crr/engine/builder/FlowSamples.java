package com.crr.engine.builder;

import com.crr.engine.builder.FlowModel.Content;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

/**
 * Ready-made flows for demos (crr/flow-samples.json): "Start from a sample" fills the whole builder
 * form in one click. A sample is only a starting draft — nothing is published until business
 * presses Publish. Optional; without the file there are no samples.
 */
@Component
public class FlowSamples {

    /** One sample: what the picker shows, and the form content it fills in. */
    public record Sample(String id, String title, String summary, Content content) {
    }

    private final List<Sample> samples;

    public FlowSamples(ObjectMapper json) {
        ClassPathResource file = new ClassPathResource("crr/flow-samples.json");
        if (!file.exists()) {
            this.samples = List.of();
            return;
        }
        try {
            this.samples = List.copyOf(json.readValue(file.getInputStream(), new TypeReference<List<Sample>>() {
            }));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read crr/flow-samples.json", e);
        }
    }

    public List<Sample> all() {
        return samples;
    }
}
