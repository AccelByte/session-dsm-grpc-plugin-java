// Copyright (c) 2026 AccelByte Inc. All Rights Reserved.
// This is licensed software from AccelByte Inc, for limitations
// and restrictions contact your company contract manager.

package net.accelbyte.session.sessiondsm.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.data.SpanData;
import net.accelbyte.sdk.core.AccelByteSDK;
import net.accelbyte.session.sessiondsm.RequestCreateGameSession;
import net.accelbyte.session.sessiondsm.ResponseCreateGameSession;
import net.accelbyte.session.sessiondsm.observability.Obs;
import net.accelbyte.session.sessiondsm.observability.Telemetry;
import net.accelbyte.session.sessiondsm.service.demo.SessionDsm;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

/**
 * SessionDsm records the game session on the span, rejects a request without a region as
 * INVALID_ARGUMENT, and keeps the async DS update in the request's trace.
 */
public class SessionDsmTests {

    @RegisterExtension
    static final OpenTelemetryExtension otel = OpenTelemetryExtension.create();

    private final Logger log = (Logger) LoggerFactory.getLogger(SessionDsm.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final SessionDsm service = new SessionDsm(mock(AccelByteSDK.class));

    @BeforeEach
    void captureLogs() {
        logs.start();
        log.addAppender(logs);
    }

    @AfterEach
    void stopCapturing() {
        log.detachAppender(logs);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aSessionIsCreatedAndRecordedOnTheSpan() {
        StreamObserver<ResponseCreateGameSession> observer = mock(StreamObserver.class);

        inSpan(() -> service.createGameSession(request().addRequestedRegion("us-east-1").build(), observer));

        verify(observer).onNext(any());
        verify(observer).onCompleted();
        SpanData span = otel.getSpans().get(0);
        assertEquals("mygame", span.getAttributes().get(Telemetry.AGS_NAMESPACE));
        assertEquals("session-1", span.getAttributes().get(Telemetry.AGS_SESSION_ID));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aRequestWithoutARegionIsInvalidArgument() {
        StreamObserver<ResponseCreateGameSession> observer = mock(StreamObserver.class);

        inSpan(() -> service.createGameSession(request().build(), observer));

        ArgumentCaptor<Throwable> error = ArgumentCaptor.forClass(Throwable.class);
        verify(observer).onError(error.capture());
        verify(observer, never()).onNext(any());
        assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(error.getValue()).getCode());
        assertEquals(StatusCode.UNSET, otel.getSpans().get(0).getStatus().getStatusCode());
        assertEquals(1, logs.list.stream().filter(line -> line.getLevel() == Level.WARN).count());
        assertEquals(0, logs.list.stream().filter(line -> line.getLevel() == Level.ERROR).count());
    }

    @Test
    void theAsyncWorkerStaysInTheRequestTraceAndReportsAFailureOnce() throws InterruptedException {
        Span request = Obs.startSpan("SessionDsm/CreateGameSessionAsync");
        Thread worker;
        try (Scope scope = request.makeCurrent()) {
            worker = SessionDsmObs.startAsyncWorker(log, () -> {
                throw new IllegalStateException("session service unavailable");
            });
        } finally {
            request.end();
        }
        worker.join(5000);

        SpanData workerSpan = otel.getSpans().stream()
                .filter(span -> span.getName().equals(SessionDsmObs.ASYNC_WORKER_SPAN))
                .findFirst().orElseThrow();
        assertEquals(request.getSpanContext().getTraceId(), workerSpan.getTraceId());
        assertEquals(request.getSpanContext().getSpanId(), workerSpan.getParentSpanId());
        assertEquals(StatusCode.ERROR, workerSpan.getStatus().getStatusCode());
        assertEquals(1, logs.list.stream().filter(line -> line.getLevel() == Level.ERROR).count());
    }

    private static RequestCreateGameSession.Builder request() {
        return RequestCreateGameSession.newBuilder().setNamespace("mygame").setSessionId("session-1");
    }

    /** The agent's SERVER span stands in for the span the attributes are added to. */
    private static void inSpan(Runnable call) {
        Span span = Obs.startSpan("SessionDsm/Call");
        try (Scope scope = span.makeCurrent()) {
            call.run();
        } finally {
            span.end();
        }
    }
}
