package com.crr.engine.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The engine's own wording — the few replies that come from the pipeline rather than from a tree
 * or an agent. Every one is a property (crr.messages.*), so a domain sets its tone without code.
 * {ticket}, {noun} and {code} are filled in where they appear.
 */
@Component
public class Messages {

    public final String chipsFallback;
    public final String clarify;
    public final String askRecord;
    public final String redirect;
    public final String handoff;
    public final String handoffUrgent;
    public final String treeHandoff;
    public final String agentUnavailable;
    public final String validatorRejected;
    public final String templatedNotice;
    public final String retry;
    public final String resolvedYes;
    public final String backToIt;

    public Messages(
            @Value("${crr.messages.chips-fallback:What do you need help with?}") String chipsFallback,
            @Value("${crr.messages.clarify:Just to be sure — which of these is it?}") String clarify,
            @Value("${crr.messages.ask-record:Which {noun} is this about?}") String askRecord,
            @Value("${crr.messages.redirect:I can only help with your account here. Pick one of these, or describe the issue:}") String redirect,
            @Value("${crr.messages.handoff:I've raised ticket {ticket} with our conversation attached. Our team will get back to you.}") String handoff,
            @Value("${crr.messages.handoff-urgent:This looks like a security matter, so I've raised an urgent ticket {ticket} with our conversation attached. Our team will contact you shortly.}") String handoffUrgent,
            @Value("${crr.messages.tree-handoff:I couldn't settle this myself, so I've raised ticket {ticket} with everything checked so far. Our team will get back to you.}") String treeHandoff,
            @Value("${crr.messages.agent-unavailable:The assistant isn't available right now — but these I can do straight away:}") String agentUnavailable,
            @Value("${crr.messages.validator-rejected:I couldn't verify part of that answer against your account, so I won't guess. The exact figures are on the screen below.}") String validatorRejected,
            @Value("${crr.messages.templated-notice:Quick answer from your account data — the AI assistant was unavailable ({code}).}") String templatedNotice,
            @Value("${crr.messages.retry:Sorry, I didn't catch that — pick one of the options.}") String retry,
            @Value("${crr.messages.resolved-yes:Great — anything else I can help with?}") String resolvedYes,
            @Value("${crr.messages.back-to-it:Back to it — did this help?}") String backToIt) {
        this.chipsFallback = chipsFallback;
        this.clarify = clarify;
        this.askRecord = askRecord;
        this.redirect = redirect;
        this.handoff = handoff;
        this.handoffUrgent = handoffUrgent;
        this.treeHandoff = treeHandoff;
        this.agentUnavailable = agentUnavailable;
        this.validatorRejected = validatorRejected;
        this.templatedNotice = templatedNotice;
        this.retry = retry;
        this.resolvedYes = resolvedYes;
        this.backToIt = backToIt;
    }

    /** Fills {ticket}, {noun} or {code} in a message. */
    public static String fill(String message, String key, String value) {
        return message.replace("{" + key + "}", value == null ? "" : value);
    }
}
