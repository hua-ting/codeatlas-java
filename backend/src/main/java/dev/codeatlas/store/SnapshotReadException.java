package dev.codeatlas.store;

import java.io.IOException;

public class SnapshotReadException extends IOException {
    public SnapshotReadException(Throwable cause) { super("Snapshot is damaged or unreadable; select another snapshot", cause); }
}
