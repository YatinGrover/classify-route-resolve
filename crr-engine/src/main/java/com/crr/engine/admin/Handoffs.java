package com.crr.engine.admin;

import com.crr.engine.session.ChatSessions.ChatSession;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The human handoff (mocked): a ticket carrying the transcript so far and the tree's
 * findings, so the person picking it up repeats nothing. Tickets live in memory and show up in
 * GET /v1/admin/analytics; a real ticketing system would be wired here.
 */
@Component
public class Handoffs {

    private final List<Map<String, Object>> tickets = new ArrayList<>();
    private final ChatAnalytics analytics;
    private final Clock clock;
    private int sequence = 0;

    public Handoffs(ChatAnalytics analytics, Clock clock) {
        this.analytics = analytics;
        this.clock = clock;
    }

    /** Raises a ticket and returns its id ("TK-0001"). */
    public synchronized String create(ChatSession session, boolean urgent, String reason, List<String> findings) {
        String id = String.format("TK-%04d", ++sequence);
        tickets.add(Map.of(
                "ticketId", id,
                "accountId", session.accountId,
                "sessionId", session.id,
                "urgent", urgent,
                "reason", reason,
                "createdAt", clock.instant().toString(),
                "transcript", List.copyOf(session.history),
                "findings", findings == null ? List.of() : List.copyOf(findings)));
        session.handedOff = true;
        analytics.handoff();
        return id;
    }

    /** The tickets raised by one account (never another account's: they carry transcripts). */
    public synchronized List<Map<String, Object>> of(String accountId) {
        return tickets.stream().filter(t -> accountId.equals(t.get("accountId"))).toList();
    }
}
