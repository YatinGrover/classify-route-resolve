package com.crr.engine.debug;

import com.crr.engine.classify.IntentClassifier.ClassifierUnavailableException;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a failed turn's exception into a named root cause: what broke, in one line for the debug
 * panel, and a message the user can act on instead of a generic "busy". The patterns are the
 * failures actually seen against the live Gemini and Jev APIs (docs/debug-mode.md).
 *
 * @param code        QUOTA, MODEL_RETIRED, MODEL_404, BAD_KEY, TIMEOUT, CALL_BUDGET, CLASSIFIER_DOWN or UNKNOWN
 * @param summary     one technical line for the debug panel
 * @param userMessage what the chat shows; always followed by the issue chips, which need no LLM
 * @param chain       the exception chain, outermost first, for the debug panel
 */
public record RootCause(String code, String summary, String userMessage, List<String> chain) {

    private static final Pattern LIMIT = Pattern.compile("limit: (\\d+), model: ([\\w.-]+)");
    private static final Pattern RETRY = Pattern.compile("retry in ([\\d.]+)s", Pattern.CASE_INSENSITIVE);

    public static RootCause of(Throwable error) {
        List<String> chain = new ArrayList<>();
        StringBuilder all = new StringBuilder();
        boolean timeout = false;
        boolean jev = false;
        for (Throwable t = error; t != null && chain.size() < 8; t = t.getCause()) {
            chain.add(t.getClass().getSimpleName() + ": " + t.getMessage());
            all.append(' ').append(t.getMessage());
            timeout |= t instanceof TimeoutException;
            jev |= t instanceof ClassifierUnavailableException;
            if (t.getClass().getSimpleName().equals("LlmCallsLimitExceededException")) {
                return new RootCause("CALL_BUDGET", "The agent used its Gemini call budget for one turn",
                        "That question needed more AI steps than one turn allows. Try asking it more narrowly, "
                                + "or pick an issue below.", chain);
            }
        }
        String text = all.toString();

        if (text.contains("429") || text.contains("RESOURCE_EXHAUSTED") || text.contains("exceeded your current quota")) {
            Matcher limit = LIMIT.matcher(text);
            Matcher retry = RETRY.matcher(text);
            String detail = limit.find()
                    ? "free tier allows " + limit.group(1) + " requests/minute on " + limit.group(2)
                    : "requests per minute exceeded";
            String wait = retry.find() ? " Retry in about " + Math.round(Double.parseDouble(retry.group(1))) + " s." : "";
            return new RootCause("QUOTA", "Gemini 429 quota exceeded: " + detail + "." + wait,
                    "The AI assistant has hit its usage limit for this minute (Gemini free tier). "
                            + "Give it a minute, or pick an issue below — those answers don't need the AI.", chain);
        }
        if (text.contains("no longer available to new users")) {
            return new RootCause("MODEL_RETIRED", "Gemini model retired for this key: set GEMINI_MODEL to a current model",
                    "The AI assistant is misconfigured right now. Pick an issue below meanwhile.", chain);
        }
        if (text.contains("API key not valid") || text.contains("API_KEY_INVALID")) {
            return new RootCause("BAD_KEY", "Gemini rejected the API key",
                    "The AI assistant isn't connected right now. Pick an issue below meanwhile.", chain);
        }
        if (text.contains("404")) {
            return new RootCause("MODEL_404", "Gemini answered 404 for the model or endpoint",
                    "The AI assistant isn't reachable right now. Pick an issue below meanwhile.", chain);
        }
        if (timeout) {
            return new RootCause("TIMEOUT", "No reply within the turn budget",
                    "The AI assistant took too long to answer. Try again, or pick an issue below.", chain);
        }
        if (jev) {
            return new RootCause("CLASSIFIER_DOWN", "Classifier unavailable: " + error.getMessage(),
                    "I couldn't read that message just now. Pick what you need help with:", chain);
        }
        return new RootCause("UNKNOWN", chain.isEmpty() ? "Unknown error" : chain.get(chain.size() - 1),
                "Something went wrong on our side. Try again, or pick an issue below.", chain);
    }
}
