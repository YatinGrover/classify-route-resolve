package com.crr.engine.debug;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.AppenderBase;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Keeps the recent server log lines of the chat pipeline in memory, so the chat's debug
 * panel can show the actual log of a turn next to the structured trace (ChatTrace).
 *
 * A logback appender on the root logger keeps the last {@link #CAPACITY} lines whose logger is
 * in the chat pipeline: our chat code and trace, Google ADK, the Gemini client (google-genai) and
 * the MCP SDK. A turn's lines are the ones logged between its start and end that mention its
 * session id, or no session id at all (library lines). Lines tagged with another session's id are
 * never shown. Off when crr.debug.enabled=false.
 */
@Component
public class LogTail {

    static final int CAPACITY = 1500;
    private static final List<String> LOGGERS = List.of(
            "com.crr",  "com.google.adk", "com.google.genai", "io.modelcontextprotocol");
    private static final Pattern SESSION = Pattern.compile("\\[CS-\\d+]");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
            .withZone(ZoneId.systemDefault());

    /** One captured log line. */
    public record Line(long at, String time, String level, String logger, String thread, String message) {
    }

    private final boolean enabled;
    private final Deque<Line> lines = new ArrayDeque<>();
    private Appender appender;

    public LogTail(@Value("${crr.debug.enabled:false}") boolean enabled) {
        this.enabled = enabled;
    }

    @PostConstruct
    void attach() {
        if (!enabled || !(LoggerFactory.getILoggerFactory() instanceof LoggerContext context)) {
            return;
        }
        appender = new Appender();
        appender.setContext(context);
        appender.setName("chat-debug-tail");
        appender.start();
        context.getLogger(Logger.ROOT_LOGGER_NAME).addAppender(appender);
    }

    @PreDestroy
    void detach() {
        if (appender != null && LoggerFactory.getILoggerFactory() instanceof LoggerContext context) {
            context.getLogger(Logger.ROOT_LOGGER_NAME).detachAppender(appender);
            appender.stop();
        }
    }

    /** A turn's log lines: inside its time window, and not another session's. */
    public List<Line> between(long from, long to, String sessionId) {
        String own = "[" + sessionId + "]";
        synchronized (lines) {
            return lines.stream()
                    .filter(l -> l.at() >= from && l.at() <= to)
                    .filter(l -> l.message().contains(own) || !SESSION.matcher(l.message()).find())
                    .toList();
        }
    }

    private final class Appender extends AppenderBase<ILoggingEvent> {
        @Override
        protected void append(ILoggingEvent event) {
            String name = event.getLoggerName();
            if (LOGGERS.stream().noneMatch(name::startsWith)) {
                return;
            }
            String message = event.getFormattedMessage();
            IThrowableProxy thrown = event.getThrowableProxy();
            if (thrown != null) {
                message += "\n  " + thrown.getClassName() + ": " + thrown.getMessage();
                for (IThrowableProxy cause = thrown.getCause(); cause != null; cause = cause.getCause()) {
                    message += "\n  caused by " + cause.getClassName() + ": " + cause.getMessage();
                }
            }
            Line line = new Line(event.getTimeStamp(), TIME.format(Instant.ofEpochMilli(event.getTimeStamp())),
                    event.getLevel().toString(), shortName(name), event.getThreadName(), message);
            synchronized (lines) {
                lines.addLast(line);
                while (lines.size() > CAPACITY) {
                    lines.removeFirst();
                }
            }
        }
    }

    /** "com.google.adk.flows.llmflows.BaseLlmFlow" → "c.g.a.f.l.BaseLlmFlow". */
    private static String shortName(String logger) {
        String[] parts = logger.split("\\.");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            sb.append(parts[i].charAt(0)).append('.');
        }
        return sb.append(parts[parts.length - 1]).toString();
    }
}
