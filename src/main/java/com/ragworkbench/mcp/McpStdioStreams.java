package com.ragworkbench.mcp;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.util.concurrent.CountDownLatch;

public final class McpStdioStreams {
    private static PrintStream protocolOut;
    private static volatile EndOfInput input;

    private McpStdioStreams() {}

    static PrintStream protocolOut() {
        return protocolOut;
    }

    static synchronized void redirectOnce() {
        if (input != null) return;
        protocolOut = System.out;
        System.setOut(System.err);
        input = new EndOfInput(System.in);
    }

    public static EndOfInput activeInput() {
        return input;
    }

    public static final class EndOfInput extends FilterInputStream {
        private final CountDownLatch stdinClosed = new CountDownLatch(1);
        private final CountDownLatch applicationReady = new CountDownLatch(1);
        private volatile boolean acceptingInput;

        private EndOfInput(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            try {
                int value = readyToRead() ? in.read() : -1;
                if (value == -1) stdinClosed.countDown();
                return value;
            } catch (IOException failure) {
                stdinClosed.countDown();
                throw failure;
            }
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            try {
                int count = readyToRead() ? in.read(bytes, offset, length) : -1;
                if (count == -1) stdinClosed.countDown();
                return count;
            } catch (IOException failure) {
                stdinClosed.countDown();
                throw failure;
            }
        }

        public void await() throws InterruptedException {
            stdinClosed.await();
        }

        public void startReading() {
            acceptingInput = true;
            applicationReady.countDown();
        }

        public void stopReading() {
            acceptingInput = false;
            applicationReady.countDown();
        }

        private boolean readyToRead() throws IOException {
            try {
                applicationReady.await();
                return acceptingInput;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Stdio reader interrupted", interrupted);
            }
        }
    }
}
