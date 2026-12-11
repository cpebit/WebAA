package it.cpeb.teslaa.helpers;

import java.util.ArrayList;
import java.util.List;

/** A resource created after cancellation is closed immediately, not leaked. */
public final class OwnedResources implements AutoCloseable {
    private final List<AutoCloseable> resources = new ArrayList<>();
    private boolean closed;

    public synchronized <T extends AutoCloseable> T retain(T resource) throws Exception {
        if (closed) {
            resource.close();
            throw new IllegalStateException("Session resources already closed");
        }
        resources.add(resource);
        return resource;
    }

    public synchronized void release(AutoCloseable resource) { resources.remove(resource); }

    @Override public synchronized void close() throws Exception {
        if (closed) return;
        closed = true;
        Exception failure = null;
        for (int index = resources.size() - 1; index >= 0; index--) {
            try { resources.get(index).close(); }
            catch (Exception error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
        }
        resources.clear();
        if (failure != null) throw failure;
    }
}
