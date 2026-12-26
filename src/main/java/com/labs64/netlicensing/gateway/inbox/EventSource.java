package com.labs64.netlicensing.gateway.inbox;

import java.util.List;
import java.util.function.UnaryOperator;

import com.labs64.netlicensing.gateway.ledger.LedgerWriter;

/**
 * A system that sends events. Turns a request into events and records in the ledger what each of them means. Its
 * settings are those under {@code gateway.sources.<name>}.
 */
public interface EventSource {

    /** Unique, and part of the address that receives the requests. */
    String name();

    /**
     * Whether the request comes from the source. Called before anything else looks at the body.
     *
     * @param header gives the value of a request header, null if there is none
     */
    boolean verify(byte[] body, UnaryOperator<String> header);

    /**
     * The events are stored as JSON until they are applied, so their content has to consist of maps, lists, texts,
     * numbers, booleans and null.
     *
     * @throws IllegalArgumentException if the body is unreadable; the message holds no part of it
     */
    List<Event> parse(byte[] body);

    /** Whether events of this type mean anything to the source. */
    boolean handles(String type);

    /**
     * Runs in a transaction of the caller, which has to undo it if this fails.
     *
     * @throws EventFailedException if the event cannot be applied
     */
    void apply(Event event, LedgerWriter ledger);
}
