package com.pulsepipe.security;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;

import java.io.IOException;

/** Enforces a body size limit for requests without Content-Length (chunked transfer encoding). */
public class SizeLimitedRequest extends HttpServletRequestWrapper {
    private final long maxBytes;

    public SizeLimitedRequest(HttpServletRequest request, long maxBytes) {
        super(request);
        this.maxBytes = maxBytes;
    }

    @Override
    public ServletInputStream getInputStream() throws IOException {
        ServletInputStream in = super.getInputStream();
        return new ServletInputStream() {
            private long count;

            @Override
            public int read() throws IOException {
                int b = in.read();
                if (b >= 0) check(1);
                return b;
            }

            @Override
            public int read(byte[] buf, int off, int len) throws IOException {
                int n = in.read(buf, off, len);
                if (n > 0) check(n);
                return n;
            }

            private void check(int n) {
                count += n;
                if (count > maxBytes) {
                    throw new RequestTooLargeException(maxBytes);
                }
            }

            @Override public boolean isFinished() { return in.isFinished(); }
            @Override public boolean isReady() { return in.isReady(); }
            @Override public void setReadListener(ReadListener l) { in.setReadListener(l); }
        };
    }

    public static class RequestTooLargeException extends RuntimeException {
        public RequestTooLargeException(long max) {
            super("Request body exceeds " + max + " bytes");
        }
    }
}
