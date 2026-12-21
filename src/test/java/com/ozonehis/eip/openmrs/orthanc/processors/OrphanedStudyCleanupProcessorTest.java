/*
 * Copyright © 2024, Ozone HIS <info@ozone-his.com>
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.ozonehis.eip.openmrs.orthanc.processors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ozonehis.eip.openmrs.orthanc.config.OrthancTokenProvider;
import com.ozonehis.eip.openmrs.orthanc.handlers.openmrs.OpenmrsAttachmentHandler;
import com.ozonehis.eip.openmrs.orthanc.handlers.openmrs.OpenmrsDiagnosticReportHandler;
import com.ozonehis.eip.openmrs.orthanc.handlers.openmrs.OpenmrsObsHandler;
import com.ozonehis.eip.openmrs.orthanc.models.obs.Attachment;
import com.ozonehis.eip.openmrs.orthanc.repository.ProcessedStudyRepository;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.apache.camel.Exchange;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * A tracked study is cleaned up only when Orthanc answers 404 for it (UVL-EMR#1044). Runs against
 * a local HTTP server standing in for Orthanc.
 */
class OrphanedStudyCleanupProcessorTest {

    private static final String STUDY = "0dff9280-2375f586-1297870c-4cbd6d1c-527e36e5";

    private static final String PATIENT = "866f25bf-d930-4886-9332-75443047e38e";

    private static final String RESULT = "5b1f1e5e-7c4a-4c62-9a0b-4d1c2f3a6b7e";

    private static final String ATTACHMENT = "a1b2c3d4-0000-4000-8000-000000000001";

    private final List<String> tokens = new ArrayList<>();

    private int status = 200;

    private HttpServer server;

    private ProcessedStudyRepository repository;

    private OpenmrsDiagnosticReportHandler reportHandler;

    private OpenmrsAttachmentHandler attachmentHandler;

    private OrphanedStudyCleanupProcessor processor;

    private Exchange exchange;

    @BeforeEach
    void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/studies/" + STUDY, httpExchange -> {
            tokens.add(httpExchange.getRequestHeaders().getFirst("token"));
            httpExchange.sendResponseHeaders(status, -1);
            httpExchange.close();
        });
        server.start();

        ProcessedStudyRepository.TrackedStudy tracked = new ProcessedStudyRepository.TrackedStudy();
        tracked.orthancStudyId = STUDY;
        tracked.patientUuid = PATIENT;
        tracked.diagnosticReportUuid = RESULT;
        repository = mock(ProcessedStudyRepository.class);
        when(repository.findAllTracked()).thenReturn(Collections.singletonList(tracked));

        Attachment attachment = new Attachment();
        attachment.setUuid(ATTACHMENT);
        attachment.setComment("Study received, orthancId=" + STUDY);
        OpenmrsObsHandler obsHandler = mock(OpenmrsObsHandler.class);
        when(obsHandler.getObsByPatientUUIDAndConceptUUID(any(), anyString(), any()))
                .thenReturn(List.of(attachment));

        reportHandler = mock(OpenmrsDiagnosticReportHandler.class);
        attachmentHandler = mock(OpenmrsAttachmentHandler.class);

        OrthancTokenProvider tokenProvider = mock(OrthancTokenProvider.class);
        when(tokenProvider.getToken()).thenReturn("a-token");

        processor = new OrphanedStudyCleanupProcessor();
        ReflectionTestUtils.setField(processor, "processedStudyRepository", repository);
        ReflectionTestUtils.setField(processor, "openmrsDiagnosticReportHandler", reportHandler);
        ReflectionTestUtils.setField(processor, "orthancTokenProvider", tokenProvider);
        ReflectionTestUtils.setField(processor, "openmrsAttachmentHandler", attachmentHandler);
        ReflectionTestUtils.setField(processor, "openmrsObsHandler", obsHandler);
        ReflectionTestUtils.setField(processor, "attachmentConceptId", "attachment-concept");
        ReflectionTestUtils.setField(processor, "orthancBaseUrl", "http://127.0.0.1:" + server.getAddress().getPort());

        exchange = mock(Exchange.class, RETURNS_DEEP_STUBS);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void shouldKeepAStudyThatOrthancStillHas() throws Exception {
        processor.process(exchange);

        assertEquals(List.of("a-token"), tokens, "Orthanc is asked with the token");
        verifyNothingDeleted();
    }

    @Test
    void shouldCleanUpAStudyThatOrthancAnswers404For() throws Exception {
        status = 404;

        processor.process(exchange);

        verify(reportHandler).deleteResult(RESULT);
        verify(attachmentHandler).deleteAttachment(ATTACHMENT);
        verify(repository).delete(STUDY);
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 500, 503})
    void shouldDeleteNothingAndKeepTrackingWhenOrthancRefusesOrFails(int answer) throws Exception {
        status = answer;

        processor.process(exchange);
        processor.process(exchange);

        assertEquals(2, tokens.size(), "the study is checked again at the next run");
        verifyNothingDeleted();
    }

    @Test
    void shouldDeleteNothingWhenOrthancCannotBeReached() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        ReflectionTestUtils.setField(processor, "orthancBaseUrl", "http://127.0.0.1:" + closedPort);

        processor.process(exchange);

        verifyNothingDeleted();
    }

    @Test
    void shouldCheckWithoutATokenWhenOrthancTokenAuthIsOff() throws Exception {
        // OAuth disabled: getToken() returns null, which OkHttp would reject as a header value
        ReflectionTestUtils.setField(processor, "orthancTokenProvider", new OrthancTokenProvider());

        processor.process(exchange);

        assertEquals(1, tokens.size(), "Orthanc is still asked");
        assertNull(tokens.get(0), "no token header is sent");
        verifyNothingDeleted();
    }

    private void verifyNothingDeleted() throws Exception {
        verify(reportHandler, never()).deleteResult(anyString());
        verify(attachmentHandler, never()).deleteAttachment(anyString());
        verify(repository, never()).delete(anyString());
    }
}
