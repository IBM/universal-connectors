package com.softwareag.adabas.auditing.logstash;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * {@link BrokerConnection} that plays a script: {@link #opens} says how each open ends, {@link #receives}
 * what each receive returns. When the receives are used up, {@link #whenDone} runs, e.g. to stop the
 * input, and receive returns no message.
 */
final class FakeConnection implements BrokerConnection {

    /** Returned by receive: no message within the wait time. */
    static final Object TIMEOUT = new Object();

    /** Per open: an exception to throw, or anything else for success; empty is success. */
    final Deque<Object> opens = new ArrayDeque<>();
    /** Per receive: a message, an exception to throw or {@link #TIMEOUT}. */
    final Deque<Object> receives = new ArrayDeque<>();
    /** Per commit: an exception to throw, or anything else for success; empty is success. */
    final Deque<Object> commitResults = new ArrayDeque<>();
    /** Messages per unit of work: a commit commits only when so many are received. */
    int unitSize = 1;
    Runnable whenDone = () -> {
    };

    volatile int openCalls;
    int receiveCalls;
    int commits;
    int backouts;
    int closes;
    private final List<byte[]> uncommitted = new ArrayList<>();

    @Override
    public String name() {
        return "fake";
    }

    @Override
    public void open() throws Exception {
        openCalls++;
        throwIfException(opens.poll());
    }

    @Override
    public byte[] receive() throws Exception {
        receiveCalls++;
        Object next = receives.poll();
        if (next == null) {
            whenDone.run();
            return null;
        }
        throwIfException(next);
        if (next == TIMEOUT) {
            return null;
        }
        uncommitted.add((byte[]) next);
        return (byte[]) next;
    }

    @Override
    public boolean commit() throws Exception {
        if (uncommitted.size() < unitSize) {
            return false;
        }
        commits++;
        throwIfException(commitResults.poll());
        uncommitted.clear();
        return true;
    }

    /** Broker sends the messages of the unit again. */
    @Override
    public void backout() {
        backouts++;
        for (int i = uncommitted.size() - 1; i >= 0; i--) {
            receives.addFirst(uncommitted.get(i));
        }
        uncommitted.clear();
    }

    @Override
    public void close() {
        closes++;
    }

    private static void throwIfException(Object result) throws Exception {
        if (result instanceof Exception e) {
            throw e;
        }
    }
}
