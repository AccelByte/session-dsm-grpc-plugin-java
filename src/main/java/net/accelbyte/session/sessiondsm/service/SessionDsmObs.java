// Copyright (c) 2026 AccelByte Inc. All Rights Reserved.
// This is licensed software from AccelByte Inc, for limitations
// and restrictions contact your company contract manager.

package net.accelbyte.session.sessiondsm.service;

import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import net.accelbyte.session.sessiondsm.observability.Obs;
import net.accelbyte.session.sessiondsm.observability.Telemetry;
import org.slf4j.Logger;

/** Observability shared by the DEMO, GAMELIFT and GCP implementations of SessionDsm. */
public final class SessionDsmObs {

    static final String ASYNC_WORKER_SPAN = "SessionDsm.CreateGameSessionAsyncWorker";

    private SessionDsmObs() {}

    /** Puts the game session's namespace and ID on the current span. */
    public static void tagSession(String namespace, String sessionId) {
        Span span = Obs.currentSpan();
        span.setAttribute(Telemetry.AGS_NAMESPACE, namespace);
        span.setAttribute(Telemetry.AGS_SESSION_ID, sessionId);
    }

    /**
     * Rejects a request the caller got wrong. That is a client error: it is logged once at WARN,
     * leaves the span status unset and is returned as INVALID_ARGUMENT.
     */
    public static void reject(Logger log, StreamObserver<?> responseObserver, String reason) {
        Obs.recordClientError(log, new IllegalArgumentException(reason), "invalid game session request");
        responseObserver.onError(Status.INVALID_ARGUMENT.withDescription(reason).asRuntimeException());
    }

    /** Work that may throw, run by {@link #startAsyncWorker}. */
    @FunctionalInterface
    public interface Work {
        void run() throws Exception;
    }

    /**
     * Runs the work that follows a CreateGameSessionAsync response on its own thread. The work
     * stays in the request's trace, in its own span, and a failure is reported once there.
     */
    public static Thread startAsyncWorker(Logger log, Work work) {
        Thread thread = new Thread(Obs.detach(() -> {
            Span span = Obs.startSpan(ASYNC_WORKER_SPAN);
            try (Scope scope = span.makeCurrent()) {
                // Caught inside the scope, so the failure is recorded on this span.
                try {
                    work.run();
                } catch (Exception e) {
                    Obs.recordError(log, e, "failed to update DS information");
                }
            } finally {
                span.end();
            }
        }));
        thread.start();
        return thread;
    }
}
