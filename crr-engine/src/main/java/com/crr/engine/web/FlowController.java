package com.crr.engine.web;

import com.crr.engine.auth.AuthInterceptor;
import com.crr.engine.builder.FlowModel.Content;
import com.crr.engine.builder.FlowModel.Flow;
import com.crr.engine.builder.FlowSamples;
import com.crr.engine.builder.FlowService;
import com.crr.engine.builder.FlowSimulator;
import com.crr.engine.builder.FlowValidator.Problem;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * The flow builder API, business users only: AuthInterceptor answers 403 to any customer token on
 * /v1/admin/flows/**. Every change is live at once — no restart.
 *
 *   GET    /v1/admin/flows/catalog          what the form offers: issues, checks, details, buttons, demo customers
 *   GET    /v1/admin/flows/samples          ready-made flows that fill the form in one click
 *   GET    /v1/admin/flows                  all flows
 *   POST   /v1/admin/flows                  new draft
 *   GET    /v1/admin/flows/{id}
 *   PUT    /v1/admin/flows/{id}             save the draft
 *   POST   /v1/admin/flows/{id}/validate    problems of the given content (unsaved edits included)
 *   POST   /v1/admin/flows/{id}/try         run the given content against a demo customer's record
 *   POST   /v1/admin/flows/{id}/publish     put the saved draft live as the next version
 *   POST   /v1/admin/flows/{id}/unpublish   take it off
 *   POST   /v1/admin/flows/{id}/restore     make an earlier version live again
 *   DELETE /v1/admin/flows/{id}             delete a flow that is not live
 */
@RestController
@RequestMapping("/v1/admin/flows")
public class FlowController {

    /** Try it: the content to run, and on which demo customer's record. */
    public record TryRequest(Content content, String accountId, String record) {
    }

    public record RestoreRequest(int version) {
    }

    private final FlowService flows;
    private final FlowSamples samples;

    public FlowController(FlowService flows, FlowSamples samples) {
        this.flows = flows;
        this.samples = samples;
    }

    @GetMapping("/samples")
    public List<FlowSamples.Sample> samples() {
        return samples.all();
    }

    @GetMapping("/catalog")
    public Map<String, Object> catalog() {
        return flows.catalog();
    }

    @GetMapping
    public List<Flow> list() {
        return flows.list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Flow create(@RequestAttribute(AuthInterceptor.ACTOR) String actor, @RequestBody(required = false) Content content) {
        return flows.create(content, actor);
    }

    @GetMapping("/{id}")
    public Flow get(@PathVariable String id) {
        return flows.get(id);
    }

    @PutMapping("/{id}")
    public Flow save(@RequestAttribute(AuthInterceptor.ACTOR) String actor, @PathVariable String id,
                     @RequestBody(required = false) Content content) {
        return flows.saveDraft(id, content, actor);
    }

    @PostMapping("/{id}/validate")
    public Map<String, List<Problem>> validate(@PathVariable String id, @RequestBody(required = false) Content content) {
        return Map.of("problems", flows.validate(id, content));
    }

    @PostMapping("/{id}/try")
    public FlowSimulator.Result tryIt(@PathVariable String id, @RequestBody TryRequest request) {
        return flows.tryIt(id, request.content(), request.accountId(), request.record());
    }

    @PostMapping("/{id}/publish")
    public Flow publish(@RequestAttribute(AuthInterceptor.ACTOR) String actor, @PathVariable String id) {
        return flows.publish(id, actor);
    }

    @PostMapping("/{id}/unpublish")
    public Flow unpublish(@RequestAttribute(AuthInterceptor.ACTOR) String actor, @PathVariable String id) {
        return flows.unpublish(id, actor);
    }

    @PostMapping("/{id}/restore")
    public Flow restore(@RequestAttribute(AuthInterceptor.ACTOR) String actor, @PathVariable String id,
                        @RequestBody RestoreRequest request) {
        return flows.restore(id, request.version(), actor);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String id) {
        flows.delete(id);
    }
}
