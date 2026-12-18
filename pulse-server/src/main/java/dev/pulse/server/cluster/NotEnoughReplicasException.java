package dev.pulse.server.cluster;

import java.io.IOException;

/** Not enough nodes are reachable to store the required number of copies. Sent as HTTP 503. */
public class NotEnoughReplicasException extends IOException {
    public NotEnoughReplicasException(String message) {
        super(message);
    }
}
