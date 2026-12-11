package hu.due.rewear.model;

/** A collection vehicle. The payload is what it may legally carry. */
public record Van(long id, String plate, String name, int payloadKg, boolean active) { }
