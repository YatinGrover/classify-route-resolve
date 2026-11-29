package com.crr.engine.spi;

/**
 * One of the user's records a message can be about: a phone number, an order, a card, a booking.
 * The classifier picks one (the "target"), rule 5 asks for one when a handler needs it, binding
 * conditions and tree {@code record.*} conditions read its kind and status.
 *
 * @param id          the full identifier, server-side only (passed to tools as the record parameter)
 * @param kind        what sort of record it is, e.g. PREPAID / POSTPAID or DOMESTIC / INTERNATIONAL;
 *                    one of {@link RecordDirectory#kinds()}
 * @param status      its state, e.g. ACTIVE or SHIPPED (binding condition {@code record_status})
 * @param label       the masked form the model and its tools see, e.g. "ending 0003" or
 *                    "order ending 4821"; never the full identifier
 * @param display     the full form shown to the signed-in user, e.g. "+91 98765 00003"
 * @param description one line for the classifier's target criteria, e.g. "Prepaid number ending 0003"
 */
public record TargetRecord(String id, String kind, String status, String label, String display, String description) {
}
